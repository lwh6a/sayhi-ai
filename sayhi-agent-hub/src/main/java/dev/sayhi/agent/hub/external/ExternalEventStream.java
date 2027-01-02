package dev.sayhi.agent.hub.external;

import dev.sayhi.agent.hub.external.ExternalHubModels.EventView;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 外部工单只读通知。消息仅作预览，状态、审批和总用量仍从详情读取。 */
@RestController
class ExternalEventStream {
  private static final int PAGE = 100;
  private final ExternalHubService hub;
  private final Semaphore slots = new Semaphore(12);
  private final Set<Subscription> streams = ConcurrentHashMap.newKeySet();
  private final ScheduledThreadPoolExecutor sender = new ScheduledThreadPoolExecutor(
      2, Thread.ofPlatform().daemon().name("external-feed-", 1).factory());

  ExternalEventStream(ExternalHubService hub) {
    this.hub = hub;
    sender.setRemoveOnCancelPolicy(true);
  }

  @PreDestroy
  void shutdown() {
    sender.shutdownNow();
    streams.forEach(Subscription::finish);
  }

  @GetMapping(value = "/api/external/projects/{projectId}/runs/{runId}/events/stream",
      produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  SseEmitter subscribe(HttpServletRequest request, HttpServletResponse response,
      @PathVariable String projectId, @PathVariable String runId,
      @RequestHeader(name = "Last-Event-ID", required = false) String last,
      @RequestParam(required = false, name = "after") String after) throws IOException {
    ExternalHubController.guard(request);
    hub.requireQueueProjectAccess(projectId);
    if (hub.readManifestReadOnly(projectId, runId) == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不可读");
    }
    String cursor = last != null && !last.isBlank() ? last : after;
    if (cursor != null && cursor.length() > 512) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "游标过长");
    }
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("X-Accel-Buffering", "no");
    Subscription stream = new Subscription(projectId, runId, cursor);
    if (!slots.tryAcquire()) {
      throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "订阅已满，请使用增量刷新");
    }
    try {
      return stream.start();
    } catch (RuntimeException failure) {
      stream.close();
      throw failure;
    }
  }

  record Item(String eventId, long seq, String attemptId, String stage, String type, String title, Long tokens) {
    static Item from(EventView e) {
      var usage = e.tokens();
      String id = ExternalHubService.previewEventId(e);
      String attempt = ExternalHubService.previewField(e.attemptId());
      String stage = ExternalHubService.previewField(e.stage());
      String title = e.title() == null ? "" : e.title();
      return new Item(id, e.seq(), attempt, stage, ExternalHubService.previewField(e.type()),
          title.substring(0, Math.min(160, title.length())),
          usage != null && usage.known() ? usage.total() : null);
    }
  }

  record Frame(String projectId, String runId, boolean reset, List<Item> events) {}

  private final class Subscription {
    private final String project;
    private final String run;
    private final SseEmitter emitter = new SseEmitter(600_000L);
    private ScheduledFuture<?> task;
    private volatile boolean closed;
    private String cursor;
    private Integer statusStamp;
    private Integer eventStamp;
    private int quiet;

    Subscription(String project, String run, String cursor) {
      this.project = project;
      this.run = run;
      this.cursor = cursor;
    }

    synchronized SseEmitter start() {
      streams.add(this);
      emitter.onCompletion(this::close);
      emitter.onTimeout(this::finish);
      emitter.onError(error -> close());
      task = sender.scheduleWithFixedDelay(this::tick, 0, 2, TimeUnit.SECONDS);
      return emitter;
    }

    synchronized boolean close() {
      if (closed) return false;
      closed = true;
      if (task != null) task.cancel(false);
      streams.remove(this);
      slots.release();
      return true;
    }

    void finish() {
      if (close()) emitter.complete();
    }

    void tick() {
      if (closed) return;
      try {
        var page = hub.progressPage(project, run, cursor);
        if (closed) return;
        boolean initial = statusStamp == null;
        boolean changed = !initial && statusStamp != page.statusStamp();
        boolean sameCursor = page.cursor().equals(cursor);
        boolean rewritten = !initial && eventStamp != page.eventStamp() && sameCursor;
        statusStamp = page.statusStamp();
        eventStamp = page.eventStamp();
        boolean reset = page.reset() || rewritten || page.events().size() > PAGE;
        if (!reset && !changed && page.events().isEmpty()) {
          // 建连不重复发送详情；空工单仍保持连接，后续元数据变动可发送空通知。
          cursor = page.cursor();
          if (!closed && (initial || ++quiet % 7 == 0)) emitter.send(SseEmitter.event().comment("keepalive"));
          return;
        }
        quiet = 0;
        var items = page.events().stream().sorted(Comparator.comparingLong(EventView::seq))
            .skip(Math.max(0, page.events().size() - PAGE)).map(Item::from).toList();
        if (closed) return;
        emitter.send(SseEmitter.event().id(page.cursor()).name("progress").reconnectTime(3000)
            .data(new Frame(project, run, reset, items)));
        cursor = page.cursor();
      } catch (IOException disconnect) {
        close(); // 容器处理已断开的响应，不再发起错误分派。
      } catch (RuntimeException unavailable) {
        finish();
      }
    }
  }
}
