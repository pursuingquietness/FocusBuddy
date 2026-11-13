package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.model.StepStatus;
import com.sharkat.aiagent.focusbuddy.model.TaskStep;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.CONFLICT;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.NOT_FOUND;

final class StepOrderPolicy {
    private final HashMap<Long, Integer> groups = new HashMap<>();
    private final HashMap<Long, StepStatus> statuses = new HashMap<>();

    StepOrderPolicy(List<TaskStep> steps, int links) {
        int group = 0;
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0 && (links & (1 << (i - 1))) == 0) group++;
            var step = steps.get(i);
            groups.put(step.id(), group);
            statuses.put(step.id(), step.status());
        }
    }

    List<Long> move(List<Long> saved, long id, int direction) {
        int from = saved.indexOf(id);
        if (from < 0) throw new BusinessDataException(NOT_FOUND);
        int to = from + direction;
        if (to < 0 || to >= saved.size() || !canSwap(id, saved.get(to))) {
            throw new BusinessDataException(CONFLICT);
        }
        var result = new ArrayList<>(saved);
        Collections.swap(result, from, to);
        return result;
    }

    List<Long> shuffle(List<Long> saved) {
        var result = new ArrayList<>(saved);
        for (int start = 0; start < saved.size();) {
            int end = start + 1;
            while (end < saved.size() && canSwap(saved.get(start), saved.get(end))) end++;
            shuffleDifferent(result.subList(start, end));
            start = end;
        }
        if (result.equals(saved)) throw new BusinessDataException(CONFLICT);
        return result;
    }

    private boolean canSwap(long first, long second) {
        return statuses.get(first) == StepStatus.TODO && statuses.get(second) == StepStatus.TODO
                && groups.get(first).equals(groups.get(second));
    }

    static void shuffleDifferent(List<Long> order) {
        if (order.size() < 2) return;
        var previous = List.copyOf(order);
        Collections.shuffle(order);
        if (previous.equals(order)) Collections.swap(order, 0, 1);
    }
}
