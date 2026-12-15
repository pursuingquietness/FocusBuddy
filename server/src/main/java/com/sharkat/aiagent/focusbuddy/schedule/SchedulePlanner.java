package com.sharkat.aiagent.focusbuddy.schedule;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

import static com.sharkat.aiagent.focusbuddy.schedule.ScheduleData.*;

final class SchedulePlanner {
    static final int MAX_BLOCKS = 288;
    static final Comparator<Block> BY_START = Comparator.comparing(Block::startsAt);

    private SchedulePlanner() { }

    static List<Slot> windows(LocalDate date, ZoneId zone, List<Slot> windows) {
        if (windows == null || windows.size() > 12) throw invalid("每天最多设置 12 个可用时段。");
        Instant start = date.atStartOfDay(zone).toInstant();
        Instant midnight = date.plusDays(1).atStartOfDay(zone).toInstant();
        Instant limit = date.plusDays(2).atStartOfDay(zone).toInstant();
        for (Slot slot : windows) {
            if (!validSlot(slot) || slot.startsAt().isBefore(start) || !slot.startsAt().isBefore(midnight)
                    || slot.endsAt().isAfter(limit) || slot.endsAt().isAfter(slot.startsAt().plus(24, ChronoUnit.HOURS))) {
                throw invalid("可用时段须从所选日期开始，最长 24 小时，可延续到次日。");
            }
        }
        var ordered = windows.stream().sorted(Comparator.comparing(Slot::startsAt)).toList();
        for (int i = 1; i < ordered.size(); i++) {
            if (overlaps(ordered.get(i - 1), ordered.get(i))) throw invalid("可用时段不能重叠。");
        }
        return ordered;
    }

    static List<Block> place(List<Item> order, List<Slot> windows, List<Block> fixed, Instant now) {
        return place(order, windows, fixed, now, MAX_BLOCKS - fixed.size());
    }

    static List<Slot> insertionWindows(List<Item> order, Item target, List<Slot> windows, List<Block> occupied,
                                       Instant earliest) {
        Instant start = earliest;
        Instant end = target.deadline();
        boolean beforeTarget = true;
        for (Item item : order) {
            // A deadline-free probe still refers to the same position in the order.
            if (item.ref().equals(target.ref())) {
                beforeTarget = false;
                continue;
            }
            var block = occupied.stream().filter(b -> duplicates(item.ref(), b.ref())).findFirst().orElse(null);
            if (block == null) {
                if (beforeTarget && item.ref().taskId() == target.ref().taskId()) return List.of();
            } else if (beforeTarget && block.endsAt().isAfter(start)) {
                start = block.endsAt();
            } else if (!beforeTarget && (end == null || block.startsAt().isBefore(end))) {
                end = block.startsAt();
            }
        }
        return clipWindows(windows, start, end);
    }

    private static List<Slot> clipWindows(List<Slot> windows, Instant start, Instant end) {
        var available = new ArrayList<Slot>();
        for (Slot window : windows) {
            Instant from = window.startsAt().isAfter(start) ? window.startsAt() : start;
            Instant to = end == null || window.endsAt().isBefore(end) ? window.endsAt() : end;
            if (from.isBefore(to)) available.add(new Slot(from, to));
        }
        return available;
    }

    static String explainFeedbackInsertionFailure(List<Item> order, Item target, List<Slot> windows,
                                                   List<Block> occupied, Instant earliest) {
        for (Item item : order) {
            if (item.ref().equals(target.ref())) break;
            if (item.ref().taskId() == target.ref().taskId()
                    && occupied.stream().noneMatch(block -> duplicates(item.ref(), block.ref()))) {
                return "该步骤的前序步骤尚未安排，受任务步骤顺序约束，暂不能直接补排。";
            }
        }

        int minutes = target.minutes();
        var rawWindows = clipWindows(windows, earliest, null);
        if (maxWindowMinutes(rawWindows) < minutes) {
            return "当前剩余可用时段不足以容纳该事项所需的 " + minutes + " 分钟，请延长可用时段后再补排。";
        }

        var noOrderWindows = clipWindows(windows, earliest, target.deadline());
        if (place(List.of(target), noOrderWindows, occupied, earliest, 1).size() > occupied.size()) {
            if (maxFreeGapMinutes(rawWindows, occupied) >= minutes) {
                return "现有可见空档受任务或步骤顺序约束不能插入此事项，请延长可用时段或调整相关顺序与安排后再补排。";
            }
            return "受任务或步骤顺序约束，符合顺序的区间内没有足够容纳 " + minutes + " 分钟的连续空档。";
        }

        var withoutDeadline = new Item(target.ref(), target.label(), minutes, null, target.eligible(),
                target.completed(), target.estimate());
        var noDeadlineWindows = insertionWindows(order, withoutDeadline, windows, occupied, earliest);
        if (place(List.of(withoutDeadline), noDeadlineWindows, occupied, earliest, 1).size() > occupied.size()) {
            return "现有合规空档均晚于该事项的截止时间，无法在截止前完成补排。";
        }

        var candidates = insertionWindows(order, target, windows, occupied, earliest);
        if (maxWindowMinutes(candidates) >= minutes) {
            return "合规时段已被现有日程占用，连续空档不足以容纳 " + minutes + " 分钟，请延长可用时段或调整已有安排。";
        }

        // Compare each independent restriction against the same remaining windows.
        var causes = new ArrayList<String>();
        if (!windows.equals(rawWindows) || rawWindows.stream().anyMatch(slot -> windowMinutes(slot) < minutes)) {
            causes.add("可用时段");
        }
        if (!noDeadlineWindows.equals(rawWindows)) causes.add("顺序约束");
        if (!noOrderWindows.equals(rawWindows)) causes.add("截止时间");
        if (candidates.stream().anyMatch(slot -> occupied.stream().anyMatch(block -> overlaps(slot, block.slot())))) {
            causes.add("现有日程占用");
        }
        if (causes.isEmpty()) return "现有日程中没有同时满足可用时段、预计时长、截止时间和排序要求的空档。";
        return "受" + String.join("、", causes) + "共同限制，当前没有可容纳 " + minutes + " 分钟的连续合规空档，原日程保持不变。";
    }

    private static long windowMinutes(Slot slot) {
        return ChronoUnit.MINUTES.between(slot.startsAt(), slot.endsAt());
    }

    private static long maxWindowMinutes(List<Slot> windows) {
        return windows.stream().mapToLong(SchedulePlanner::windowMinutes).max().orElse(0);
    }

    private static long maxFreeGapMinutes(List<Slot> windows, List<Block> occupied) {
        var ordered = occupied.stream().sorted(BY_START).toList();
        long longest = 0;
        for (Slot window : windows) {
            Instant cursor = window.startsAt();
            for (Block block : ordered) {
                if (!block.startsAt().isBefore(window.endsAt())) break;
                if (!block.endsAt().isAfter(cursor)) continue;
                if (block.startsAt().isAfter(cursor)) {
                    longest = Math.max(longest, ChronoUnit.MINUTES.between(cursor, block.startsAt()));
                }
                if (block.endsAt().isAfter(cursor)) cursor = block.endsAt();
                if (!cursor.isBefore(window.endsAt())) break;
            }
            if (cursor.isBefore(window.endsAt())) {
                longest = Math.max(longest, ChronoUnit.MINUTES.between(cursor, window.endsAt()));
            }
        }
        return longest;
    }

    static List<Block> place(List<Item> order, List<Slot> windows, List<Block> fixed, Instant now, int limit) {
        var result = new ArrayList<>(fixed);
        var blocked = new HashSet<Long>();
        Instant cursor = now.equals(now.truncatedTo(ChronoUnit.MINUTES))
                ? now : now.truncatedTo(ChronoUnit.MINUTES).plusSeconds(60);
        for (int index = 0; index < order.size() && result.size() - fixed.size() < limit; index++) {
            Item item = order.get(index);
            if (!item.eligible()) continue;
            var existing = result.stream().filter(b -> duplicates(item.ref(), b.ref())).findFirst();
            if (existing.isPresent()) {
                if (existing.get().endsAt().isAfter(cursor)) cursor = existing.get().endsAt();
                continue;
            }
            if (blocked.contains(item.ref().taskId())) continue;
            // A later, already placed step limits where we can put its predecessors.
            Instant deadline = item.deadline();
            for (Block block : fixed) {
                if (block.ref() != null && item.ref().taskId() == block.ref().taskId()) {
                    for (int i = index + 1; i < order.size(); i++) {
                        if (order.get(i).ref().equals(block.ref())
                                && (deadline == null || block.startsAt().isBefore(deadline))) deadline = block.startsAt();
                    }
                }
            }
            var block = findSlot(item, deadline, windows, result, cursor);
            if (block == null) {
                blocked.add(item.ref().taskId());
                continue;
            }
            result.add(block);
            cursor = block.endsAt();
        }
        return result.stream().sorted(BY_START).toList();
    }

    private static Block findSlot(Item item, Instant deadline, List<Slot> windows, List<Block> occupied, Instant cursor) {
        var ordered = occupied.stream().sorted(BY_START).toList();
        for (Slot window : windows) {
            Instant start = window.startsAt().isAfter(cursor) ? window.startsAt() : cursor;
            Instant end = start.plusSeconds(item.minutes() * 60L);
            for (Block block : ordered) {
                if (overlaps(new Slot(start, end), block.slot())) {
                    start = block.endsAt();
                    end = start.plusSeconds(item.minutes() * 60L);
                }
            }
            if (!end.isAfter(window.endsAt()) && (deadline == null || !end.isAfter(deadline))) {
                return new Block(item.ref(), start, end, false);
            }
        }
        return null;
    }

    /** The protected list contains old blocks allowed to remain even when their inputs have changed. */
    static List<Block> validate(List<Block> blocks, List<Item> catalog, List<Slot> windows,
                                List<Block> protectedBlocks, Instant now) {
        if (blocks == null || blocks.size() > MAX_BLOCKS || blocks.stream().anyMatch(Objects::isNull)) {
            throw invalid("日程时间块数量无效。");
        }
        for (Block block : blocks) {
            if (!validSlot(block.slot())) throw invalid("每个时间块的结束时间须晚于开始时间。");
            if (protectedBlocks.contains(block)) continue;
            if (block.startsAt().isBefore(now)) throw invalid("新增或修改的时间块须安排在未来。");
            if (windows.stream().noneMatch(w -> !block.startsAt().isBefore(w.startsAt())
                    && !block.endsAt().isAfter(w.endsAt()))) throw invalid("时间块超出可用时段。");
            if (block.ref() == null) continue;
            Item item = catalog.stream().filter(i -> i.ref().equals(block.ref()) && i.eligible()).findFirst()
                    .orElseThrow(() -> invalid("只能安排自己尚未完成或取消的任务和微步骤。"));
            if (item.deadline() != null && block.endsAt().isAfter(item.deadline())) {
                throw invalid("时间块结束时间超过任务或微步骤的截止时间。");
            }
        }
        var ordered = blocks.stream().sorted(BY_START).toList();
        for (int i = 0; i < ordered.size(); i++) {
            var block = ordered.get(i);
            if (i > 0 && overlaps(ordered.get(i - 1).slot(), block.slot())) throw invalid("时间块发生重叠。");
            if (ordered.subList(0, i).stream().anyMatch(b -> duplicates(b.ref(), block.ref()))) {
                throw invalid("同一任务或微步骤不能重复安排。");
            }
        }
        return ordered;
    }

    static boolean duplicates(Ref left, Ref right) {
        return left != null && right != null && left.taskId() == right.taskId()
                && (left.stepId() == null || right.stepId() == null || left.stepId().equals(right.stepId()));
    }

    static boolean overlaps(Slot left, Slot right) {
        return left.startsAt().isBefore(right.endsAt()) && right.startsAt().isBefore(left.endsAt());
    }

    private static boolean validSlot(Slot slot) {
        return slot != null && slot.startsAt() != null && slot.endsAt() != null
                && slot.startsAt().isBefore(slot.endsAt())
                && slot.startsAt().getNano() == 0 && slot.endsAt().getNano() == 0;
    }

    static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
