package com.sharkat.aiagent.focusbuddy.schedule;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static com.sharkat.aiagent.focusbuddy.schedule.ScheduleData.*;
import static org.junit.jupiter.api.Assertions.*;

class SchedulePlannerTest {
    private final Ref first = new Ref(1, 11L);
    private final Ref second = new Ref(1, 12L);
    private final Ref other = new Ref(2, null);
    private final List<Slot> available = List.of(new Slot(at("09:00"), at("09:45")));
    private final List<Item> order = List.of(new Item(first, "First", 15, at("09:10"), true),
            new Item(second, "Second", 15, null, true), new Item(other, "Other", 15, null, true));

    @Test
    void leavesAnImpossibleStepAndItsSuccessorUnplannedAndUsesRemainingTime() {
        var blocks = SchedulePlanner.place(order, available, List.of(), at("08:00"));
        assertEquals(List.of(new Block(other, at("09:00"), at("09:15"), false)), blocks);
    }

    @Test
    void keepsFixedBlocksAndPlacesInTheSelectedSequence() {
        var rest = new Block(null, at("09:10"), at("09:20"), true);
        var blocks = SchedulePlanner.place(List.of(order.getLast(), new Item(first, "First", 10, null, true)),
                available, List.of(rest), at("08:00"));
        assertEquals(List.of(rest, new Block(other, at("09:20"), at("09:35"), false),
                new Block(first, at("09:35"), at("09:45"), false)), blocks);
    }

    @Test
    void rejectsOverlapForeignReferencesDeadlineAndRepeatedExecution() {
        var valid = new Block(other, at("09:10"), at("09:25"), false);
        var rest = new Block(null, at("09:24"), at("09:29"), true);
        assertThrows(IllegalArgumentException.class,
                () -> SchedulePlanner.validate(List.of(valid, rest), order, available, List.of(), at("08:00")));
        assertThrows(IllegalArgumentException.class, () -> SchedulePlanner.validate(
                List.of(new Block(new Ref(999, null), at("09:00"), at("09:10"), true)),
                order, available, List.of(), at("08:00")));
        assertThrows(IllegalArgumentException.class, () -> SchedulePlanner.validate(
                List.of(new Block(first, at("09:00"), at("09:15"), true)),
                order, available, List.of(), at("08:00")));
        assertThrows(IllegalArgumentException.class, () -> SchedulePlanner.validate(
                List.of(valid, new Block(other, at("09:25"), at("09:40"), true)),
                order, available, List.of(), at("08:00")));
    }

    @Test
    void acceptsOvernightWindowAndRejectsInvalidDayAndOverlap() {
        var date = LocalDate.parse("2030-01-01");
        var zone = ZoneId.of("Asia/Shanghai");
        var overnight = new Slot(Instant.parse("2030-01-01T15:00:00Z"), Instant.parse("2030-01-01T17:00:00Z"));
        assertEquals(List.of(overnight), SchedulePlanner.windows(date, zone, List.of(overnight)));
        assertThrows(IllegalArgumentException.class, () -> SchedulePlanner.windows(date, zone, List.of(overnight, overnight)));
        assertThrows(IllegalArgumentException.class, () -> SchedulePlanner.windows(date.plusDays(1), zone, List.of(overnight)));
    }

    @Test
    void explainsFeedbackRescheduleFailureAndAllowsExtendingWindowForSeventhBlock() {
        // Section 6 case: 19:00-21:00 has 6 confirmed items (with a visible 5-min gap 19:10-19:15 before step 2),
        // target step 2 of exercise task cannot enter 19:10-19:15 due to order constraint after step 1 (ends 21:00).
        var w1 = new Slot(at("19:00"), at("21:00"));
        var step1 = new Item(new Ref(10, 101L), "Exercise 1", 10, null, true);
        var step2 = new Item(new Ref(10, 102L), "Exercise 2", 1, null, true);
        var b1 = new Block(new Ref(20, 201L), at("19:00"), at("19:10"), false);
        var b2 = new Block(new Ref(20, 202L), at("19:15"), at("19:45"), false);
        var b3 = new Block(new Ref(30, 301L), at("19:45"), at("20:10"), false);
        var b4 = new Block(new Ref(30, 302L), at("20:10"), at("20:30"), false);
        var b5 = new Block(new Ref(40, 401L), at("20:30"), at("20:50"), false);
        var b6 = new Block(step1.ref(), at("20:50"), at("21:00"), false);
        var six = List.of(b1, b2, b3, b4, b5, b6);
        var order = List.of(
                new Item(b1.ref(), "T20-1", 10, null, true), new Item(b2.ref(), "T20-2", 30, null, true),
                new Item(b3.ref(), "T30-1", 25, null, true), new Item(b4.ref(), "T30-2", 20, null, true),
                new Item(b5.ref(), "T40-1", 20, null, true), step1, step2);

        assertTrue(SchedulePlanner.insertionWindows(order, step2, List.of(w1), six, at("19:00")).isEmpty());
        String orderBlocked = SchedulePlanner.explainFeedbackInsertionFailure(order, step2, List.of(w1), six, at("19:00"));
        assertTrue(orderBlocked.contains("顺序约束"), orderBlocked);

        var extended = List.of(new Slot(at("19:00"), at("22:00")));
        var seven = SchedulePlanner.place(List.of(step2),
                SchedulePlanner.insertionWindows(order, step2, extended, six, at("19:00")), six, at("19:00"), 1);
        assertEquals(7, seven.size());
        assertTrue(seven.containsAll(six));
        assertTrue(seven.contains(new Block(step2.ref(), at("21:00"), at("21:01"), false)));
    }

    @Test
    void explainsPredecessorWindowDeadlineOccupancyAndCombinedCauses() {
        var predecessor = new Item(first, "First", 15, null, true);
        var target = new Item(second, "Second", 15, null, true);
        String missingPrior = SchedulePlanner.explainFeedbackInsertionFailure(
                List.of(predecessor, target), target, available, List.of(), at("08:00"));
        assertTrue(missingPrior.contains("前序步骤尚未安排"), missingPrior);

        String shortWindow = SchedulePlanner.explainFeedbackInsertionFailure(
                List.of(target), new Item(second, "Second", 60, null, true), available, List.of(), at("08:00"));
        assertTrue(shortWindow.contains("剩余可用时段不足"), shortWindow);

        var tightDeadline = new Item(second, "Second", 15, at("09:10"), true);
        var occupiedEarly = List.of(new Block(other, at("09:00"), at("09:15"), false));
        String deadlineBlocked = SchedulePlanner.explainFeedbackInsertionFailure(
                List.of(tightDeadline), tightDeadline, available, occupiedEarly, at("08:00"));
        assertTrue(deadlineBlocked.contains("截止时间"), deadlineBlocked);

        var split = List.of(new Block(other, at("09:10"), at("09:35"), false));
        String occupancyBlocked = SchedulePlanner.explainFeedbackInsertionFailure(
                List.of(target), target, available, split, at("08:00"));
        assertTrue(occupancyBlocked.contains("占用"), occupancyBlocked);

        var longTarget = new Item(second, "Second", 30, at("09:40"), true);
        var laterBlock = new Block(other, at("09:20"), at("09:35"), false);
        String combined = SchedulePlanner.explainFeedbackInsertionFailure(
                List.of(longTarget, new Item(other, "Other", 15, null, true)),
                longTarget, available, List.of(laterBlock), at("09:00"));
        assertTrue(combined.contains("顺序约束") && combined.contains("截止时间"), combined);
        assertFalse(combined.contains("前序步骤"));
    }

    private static Instant at(String time) {
        return Instant.parse("2030-01-01T" + time + ":00Z");
    }
}
