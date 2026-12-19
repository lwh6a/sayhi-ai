package dev.sayhi.agent.api;

import dev.sayhi.agent.api.CollabState.Event;
import dev.sayhi.agent.api.CollabState.Question;
import dev.sayhi.agent.api.CollabState.Task;
import java.util.List;

/** 对外可读的协作状态。stateVersion 每次提交递增，frozen 表示本话题仍被该轮独占。 */
public record CollabInfo(int stateVersion, boolean frozen, boolean approvalRequired, String submittedBy,
                         int cursorStep, int piCalls, int taskLimit, int callLimit,
                         String exitReason, String summary, List<Task> tasks, List<Question> questions,
                         List<Event> events) {

    public static CollabInfo of(int stateVersion, boolean frozen, boolean approvalRequired, String submittedBy,
                                CollabState state) {
        return new CollabInfo(stateVersion, frozen, approvalRequired, submittedBy, state.cursorStep(), state.piCalls(),
                state.taskLimit(), state.callLimit(), state.exitReason(), state.summary(), state.tasks(),
                state.questions(), state.events());
    }
}
