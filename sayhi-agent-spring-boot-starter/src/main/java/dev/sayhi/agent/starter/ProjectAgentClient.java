package dev.sayhi.agent.starter;

import dev.sayhi.agent.api.AuditPage;
import dev.sayhi.agent.api.CollabReceipt;
import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunPage;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import dev.sayhi.agent.api.UsageReport;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

public interface ProjectAgentClient {
    List<String> roles();

    RunAccepted submit(SubmitRunRequest request);

    RunAccepted submit(SubmitRunRequest request, List<Path> files);

    RunDetail getRun(String runId);

    List<ThreadSummary> threads();

    ThreadDetail getThread(String threadId);

    void closeThread(String threadId);

    String getReport(String runId);

    void requestSummary(String runId);

    /** 按读取详情时的状态撤回任务。若已获批、已领取或协作版本改变，服务端返回冲突。 */
    RunAccepted cancel(RunDetail run);

    CollabReceipt answerQuestion(String runId, String questionId, String answer);

    void terminate(String runId, String questionId);

    /** 只读项目任务。mine 按提交人筛选。status 传 null 查询六类状态，首页 cursor 传 null。 */
    RunPage runs(boolean mine, RunStatus status, String cursor, int limit);

    /** 按 Pi 步骤开始时间汇总用量。包含起点，不含终点，最多 31 天。 */
    UsageReport usage(boolean mine, Instant from, Instant to);

    /** 允许已开始的步骤收尾。回执为 RUNNING 时仍需查询详情，直到状态变为 CANCELLED。 */
    RunAccepted stop(RunDetail run);

    /** 管理员查询当前项目环境的操作记录。runId 可空，首页 before 传 null。 */
    AuditPage audit(String runId, Long before, int limit);
}
