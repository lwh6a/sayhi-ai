package dev.sayhi.agent.api;

/** replyTo 指向同一任务中提出问题的步骤。只有成功的 ask_peer 才会产生 question。 */
public record DiscussionTurn(Phase phase, Integer replyTo, Question question) {
    public enum Phase { OPENING, REPLY, SUMMARY }

    public record Question(String to, String text) {}
}
