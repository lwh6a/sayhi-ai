package dev.sayhi.agent.worker;

/** 可直接向任务提交方说明的执行失败原因。 */
public final class WorkerException extends RuntimeException {
    public WorkerException(String message) {
        super(message);
    }
}
