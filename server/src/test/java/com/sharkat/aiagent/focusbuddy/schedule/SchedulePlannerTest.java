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

    private static Instant at(String time) {
        return Instant.parse("2030-01-01T" + time + ":00Z");
    }
}
