package dev.sayhi.agent.hub.external;

import java.util.List;

/**
 * SH-19 批量交付前互相影响只读预检的数据模型。
 *
 * <p>仅用于只读结论展示，不承载任何保存、审批、合并、推送或 Git 写入；
 * 字段为白名单精简结构，不回显原始预检报告、凭证、绝对路径或会话。
 */
public final class ExternalBatchDeliveryPreflightModels {

  private ExternalBatchDeliveryPreflightModels() {}

  /** 单张工单在批量预检中的结论（按输入顺序）。 */
  public record TicketView(
      int position,
      String ticketId,
      String conclusion,
      List<String> blockingReasons,
      String shortPatch,
      String baseline,
      String mainline,
      String nextStep) {}

  /** 需人工核对的工单组合：目标分支不一致、当前主线不一致或变更路径交集。 */
  public record ComboView(
      String kind, List<String> ticketIds, List<String> details, String nextStep) {}

  /** 批量只读预检精简结果；{@code blocked} 为真时不得视为可放行。 */
  public record BatchPreflightView(
      String checkedAt,
      String project,
      boolean blocked,
      String conclusion,
      String statement,
      List<String> inputIssues,
      List<TicketView> tickets,
      List<ComboView> combos,
      List<String> nextSteps) {}
}
