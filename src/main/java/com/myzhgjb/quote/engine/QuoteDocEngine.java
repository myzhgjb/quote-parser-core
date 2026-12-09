package com.myzhgjb.quote.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.quote.approval.ApprovalJournal;
import com.myzhgjb.quote.audit.AuditService;
import com.myzhgjb.quote.checkpoint.Checkpoint;
import com.myzhgjb.quote.checkpoint.CheckpointStore;
import com.myzhgjb.quote.domain.QuoteDoc;
import com.myzhgjb.quote.idempotency.IdempotencyService;
import com.myzhgjb.quote.llm.LlmAdvisor;
import com.myzhgjb.quote.statemachine.QuoteDocState;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 供应商报价解析编排引擎。
 * 确定性部分：状态机白名单、检查点、幂等、审批门禁、审计。
 * 模型只读：LlmAdvisor 仅生成文字建议，不参与任何状态/金额/审批决策。
 */
@Service
public class QuoteDocEngine {

    private final Map<String, QuoteDoc> cases = new ConcurrentHashMap<>();
    private final CheckpointStore checkpoints;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final ApprovalJournal journal;
    private final LlmAdvisor advisor;
    private final ObjectMapper mapper = new ObjectMapper();

    public QuoteDocEngine(CheckpointStore checkpoints, IdempotencyService idempotency,
                            AuditService audit, ApprovalJournal journal, LlmAdvisor advisor) {
        this.checkpoints = checkpoints;
        this.idempotency = idempotency;
        this.audit = audit;
        this.journal = journal;
        this.advisor = advisor;
    }

    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpoints.listRuns()) {
            Optional<Checkpoint> last = checkpoints.loadLatest(runId);
            if (last.isEmpty()) continue;
            try {
                QuoteDoc e = mapper.readValue(last.get().payload(), QuoteDoc.class);
                if (!e.state().isTerminal()) cases.putIfAbsent(e.docNo, e);
            } catch (Exception ex) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + ex.getMessage());
            }
        }
    }

    public synchronized QuoteDoc create(Object[] vals) {
        String no = "QTD" + System.currentTimeMillis() % 10_000_000;
        QuoteDoc e = QuoteDoc.create(no, vals);
        cases.put(no, e);
        checkpoint(e, "create");
        audit.record(no, "create", "系统", "创建报价单", no, 0, "OK");
        return e;
    }

    /** 推进到下一状态：只能按状态机白名单走一步 */
    public synchronized QuoteDoc advance(String no, String actor) {
        QuoteDoc e = require(no);
        QuoteDocState next = switch (e.state()) {
            case DRAFT -> QuoteDocState.PARSED;
            case PARSED -> QuoteDocState.CHECKING;
            default -> throw new IllegalStateException("当前状态需走审批或执行，不能简单推进: " + e.state);
        };
        transition(e, next, "advance");
        audit.record(no, "advance", actor == null ? "操作员" : actor, "解析报价",
                e.state + " / " + no, 0, "OK");
        return e;
    }

    /** 审批门禁：只有审批态能通过，决策独立落盘 */
    public synchronized Map<String, Object> approve(String no, String actor, String comment, boolean pass) {
        QuoteDoc e = require(no);
        if (e.state() != QuoteDocState.CHECKING) {
            throw new IllegalStateException("当前状态不允许审批: " + e.state);
        }
        String op = actor == null || actor.isBlank() ? "复核员" : actor;
        String note = comment == null || comment.isBlank() ? (pass ? "同意" : "退回") : comment;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("operator", op); d.put("decision", pass ? "APPROVED" : "REJECTED");
        d.put("comment", note); d.put("at", Instant.now().toString());
        e.decisions.add(d);
        journal.append(no, 1, "复核员", op, pass ? "APPROVED" : "REJECTED", note);
        transition(e, pass ? QuoteDocState.APPROVED : QuoteDocState.REJECTED, pass ? "approved" : "rejected");
        audit.record(no, "approve", op, pass ? "审批通过" : "审批驳回", note, 0, pass ? "OK" : "REJECTED");
        return Map.of("entity", e.toView(), "approved", pass);
    }

    /** 终态动作：走幂等账本，重复调用不重复执行 */
    public synchronized Map<String, Object> execute(String no, boolean simulateFail) {
        QuoteDoc e = require(no);
        Map<String, Object> view = new LinkedHashMap<>();
        if (e.state().isTerminal() && e.state() == QuoteDocState.FILED) {
            view.put("entity", e.toView());
            view.put("duplicated", true);
            view.put("message", "已办结，幂等账本返回原结果，未重复执行");
            return view;
        }
        if (e.state() != QuoteDocState.APPROVED) {
            throw new IllegalStateException("尚未审批通过，不能入账归档。当前状态: " + e.state);
        }
        if (simulateFail) {
            e.lastError = "外部通道超时（模拟）";
            e.touch();
            checkpoint(e, "execute-fail");
            audit.record(no, "execute", "外部通道", "入账归档失败", e.lastError, 1200, "FAIL");
            view.put("entity", e.toView());
            view.put("failed", true);
            view.put("message", "入账归档失败：" + e.lastError + "，可重试（幂等键不变）");
            return view;
        }
        String bizKey = no + ":EXEC";
        String key = idempotency.key(bizKey, String.valueOf(e.hashCode()));
        idempotency.execute(key, bizKey, () -> "OK", s -> s, s -> s);
        transition(e, QuoteDocState.FILED, "executed");
        e.lastError = null;
        audit.record(no, "execute", "系统", "入账归档成功", "幂等键 " + bizKey, 860, "OK");
        view.put("entity", e.toView());
        view.put("duplicated", false);
        view.put("message", "入账归档成功");
        return view;
    }

    /** DeepSeek 只读顾问：失败/未配置自动降级，绝不影响确定性流程 */
    public Map<String, Object> advise(String no) {
        QuoteDoc e = require(no);
        return advisor.advise(e.toView());
    }

    public Map<String, Object> detail(String no) {
        QuoteDoc e = require(no);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("entity", e.toView());
        List<Map<String, Object>> cps = new ArrayList<>();
        for (Checkpoint cp : checkpoints.loadAll("RUN-" + no)) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("seq", cp.seq()); x.put("step", cp.step());
            x.put("state", cp.state()); x.put("createdAt", cp.createdAt());
            cps.add(x);
        }
        m.put("checkpoints", cps);
        m.put("journal", journal.view(no));
        m.put("audit", audit.view(no));
        return m;
    }

    public Map<String, Object> dashboard() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", cases.size());
        m.put("draft", cases.values().stream().filter(e -> e.state.equals("DRAFT")).count());
        m.put("parsed", cases.values().stream().filter(e -> e.state.equals("PARSED")).count());
        m.put("checking", cases.values().stream().filter(e -> e.state.equals("CHECKING")).count());
        m.put("approved", cases.values().stream().filter(e -> e.state.equals("APPROVED")).count());
        m.put("rejected", cases.values().stream().filter(e -> e.state.equals("REJECTED")).count());
        m.put("filed", cases.values().stream().filter(e -> e.state.equals("FILED")).count());
        m.put("auditEvents", audit.count());
        m.put("checkpointRuns", checkpoints.listRuns().size());
        m.put("idempotencyEntries", idempotency.size());
        m.put("llmEnabled", advisor.isEnabled());
        return m;
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (QuoteDoc e : cases.values().stream()
                .sorted((a, b) -> Long.compare(b.createdAtMillis, a.createdAtMillis)).toList()) {
            list.add(e.toView());
        }
        return list;
    }

    public synchronized Map<String, Object> simulateCrash(String no) {
        QuoteDoc e = require(no);
        int n = checkpoints.count(e.runId);
        cases.remove(no);
        audit.record(no, "crash", "演练", "模拟强杀进程",
                "内存上下文已丢弃，磁盘检查点保留 " + n + " 条", 0, "CRASH");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crashed", true);
        m.put("checkpointCount", n);
        m.put("stateBeforeCrash", e.state);
        return m;
    }

    public synchronized QuoteDoc resume(String no) {
        Optional<Checkpoint> last = checkpoints.loadLatest("RUN-" + no);
        if (last.isEmpty()) throw new IllegalStateException("没有可恢复的检查点: " + no);
        try {
            QuoteDoc e = mapper.readValue(last.get().payload(), QuoteDoc.class);
            cases.put(e.docNo, e);
            audit.record(no, "resume", "系统", "从检查点恢复",
                    "恢复到第 " + e.cpSeq + " 帧 / 状态 " + e.state, 0, "OK");
            return e;
        } catch (Exception ex) {
            throw new IllegalStateException("检查点反序列化失败: " + no, ex);
        }
    }

    public synchronized Map<String, Object> seedDemo() {
                java.util.List<Map<String, Object>> created = new ArrayList<>();
        QuoteDoc c0 = create(new Object[]{"华辰电子", "Q4-报价单-A.pdf", 1280000, "CNY"});
        created.add(c0.toView());
        QuoteDoc c1 = create(new Object[]{"远东精密", "bom-2026Q4.xlsx", 489000, "CNY"});
        advance(c1.docNo, "演示");
        created.add(c1.toView());
        QuoteDoc c2 = create(new Object[]{"恒立机电", "quote-final-v3.pdf", 265000, "USD"});
        advance(c2.docNo, "演示");
        advance(c2.docNo, "演示");
        created.add(c2.toView());
        QuoteDoc c3 = create(new Object[]{"中拓材料", "价格确认函.docx", 79800, "CNY"});
        advance(c3.docNo, "演示");
        advance(c3.docNo, "演示");
        approve(c3.docNo, "复核员", "演示通过", true);
        created.add(c3.toView());
        return Map.of("created", created.size(), "entities", created);
    }

    public synchronized void resetAll() {
        cases.clear();
        for (String r : checkpoints.listRuns()) checkpoints.clear(r);
        journal.clear();
        audit.reset();
    }

    public QuoteDoc require(String no) {
        QuoteDoc e = cases.get(no);
        if (e == null) throw new IllegalArgumentException("报价单不存在: " + no);
        return e;
    }

    private void transition(QuoteDoc e, QuoteDocState next, String step) {
        e.state().requireTransitionTo(next);
        e.setState(next);
        checkpoint(e, step);
    }

    private void checkpoint(QuoteDoc e, String step) {
        long seq = checkpoints.count(e.runId) + 1;
        e.cpSeq = (int) seq;
        e.touch();
        checkpoints.append(e.runId, seq, step, e.state, e);
    }
}
