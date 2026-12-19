package dev.sayhi.agent.api;

import java.util.List;

/** 额度按答疑发言计，首轮和最终汇总另计。待答问题按提问步骤编号排序。 */
public record DiscussionInfo(int replyLimit, boolean summaryRequested, List<Integer> pendingQuestions,
                             String conclusion) {}
