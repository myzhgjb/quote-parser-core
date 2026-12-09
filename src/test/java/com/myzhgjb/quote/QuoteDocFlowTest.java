package com.myzhgjb.quote;

import com.myzhgjb.quote.approval.ApprovalJournal;
import com.myzhgjb.quote.audit.AuditService;
import com.myzhgjb.quote.checkpoint.CheckpointStore;
import com.myzhgjb.quote.domain.QuoteDoc;
import com.myzhgjb.quote.engine.QuoteDocEngine;
import com.myzhgjb.quote.idempotency.IdempotencyService;
import com.myzhgjb.quote.llm.LlmAdvisor;
import com.myzhgjb.quote.statemachine.QuoteDocState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 纯单元测试（不启动 Spring 上下文），覆盖确定性核心与模型降级。 */
class QuoteDocFlowTest {

    @TempDir Path tmp;
    private QuoteDocEngine engine;
    private CheckpointStore cps;
    private AuditService audit;
    private LlmAdvisor advisor;

    @BeforeEach
    void setUp() {
        String dir = tmp.toString();
        cps = new CheckpointStore(dir);
        audit = new AuditService(dir);
        IdempotencyService idem = new IdempotencyService(dir);
        ApprovalJournal journal = new ApprovalJournal(dir);
        advisor = new LlmAdvisor("", "https://api.deepseek.com", "deepseek-flash");
        engine = new QuoteDocEngine(cps, idem, audit, journal, advisor);
    }

    private QuoteDoc newCase() { return engine.create(new Object[]{"华辰电子", "Q4-报价单-A.pdf", 1280000, "CNY"}); }

    @Test void t01_stateMachineAllowsOnlyWhitelistedTransitions() {
        assertTrue(QuoteDocState.DRAFT.canTransitionTo(QuoteDocState.PARSED));
        assertFalse(QuoteDocState.DRAFT.canTransitionTo(QuoteDocState.FILED));
    }

    @Test void t02_illegalTransitionThrows() {
        assertThrows(IllegalStateException.class,
                () -> QuoteDocState.DRAFT.requireTransitionTo(QuoteDocState.FILED));
    }

    @Test void t03_terminalStateHasNoNext() {
        assertTrue(QuoteDocState.FILED.isTerminal());
        assertTrue(QuoteDocState.FILED.allowedNext().isEmpty());
    }

    @Test void t04_createWritesCheckpoint() {
        QuoteDoc e = newCase();
        assertEquals(1, cps.count(e.runId));
        assertEquals("DRAFT", e.state);
    }

    @Test void t05_checkpointSequenceIsContinuous() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        assertEquals(0L, cps.firstGap(e.runId));
        assertEquals(2, cps.count(e.runId));
    }

    @Test void t06_advanceFollowsWhitelist() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        assertEquals("PARSED", e.state);
        engine.advance(e.docNo, "测试");
        assertEquals("CHECKING", e.state);
    }

    @Test void t07_cannotApproveBeforeReviewState() {
        QuoteDoc e = newCase();
        assertThrows(IllegalStateException.class,
                () -> engine.approve(e.docNo, "复核员", "同意", true));
    }

    @Test void t08_approvePassMovesToApproved() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        engine.advance(e.docNo, "测试");
        engine.approve(e.docNo, "复核员", "同意", true);
        assertEquals("APPROVED", e.state);
        assertEquals(1, e.decisions.size());
    }

    @Test void t09_approveRejectIsTerminal() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        engine.advance(e.docNo, "测试");
        engine.approve(e.docNo, "复核员", "退回", false);
        assertEquals("REJECTED", e.state);
        assertTrue(e.state().isTerminal());
    }

    @Test void t10_executeIsIdempotent() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        engine.advance(e.docNo, "测试");
        engine.approve(e.docNo, "复核员", "同意", true);
        Map<String, Object> first = engine.execute(e.docNo, false);
        assertFalse((Boolean) first.get("duplicated"));
        Map<String, Object> again = engine.execute(e.docNo, false);
        assertTrue((Boolean) again.get("duplicated"));
    }

    @Test void t11_executeFailureIsRetryable() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        engine.advance(e.docNo, "测试");
        engine.approve(e.docNo, "复核员", "同意", true);
        assertTrue((Boolean) engine.execute(e.docNo, true).get("failed"));
        assertEquals("APPROVED", e.state);
        assertFalse((Boolean) engine.execute(e.docNo, false).get("duplicated"));
    }

    @Test void t12_crashThenResumeFromCheckpoint() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        String no = e.docNo;
        String state = e.state;
        engine.simulateCrash(no);
        assertThrows(IllegalArgumentException.class, () -> engine.require(no));
        QuoteDoc back = engine.resume(no);
        assertEquals(state, back.state);
        assertEquals(no, back.docNo);
    }

    @Test void t13_auditRecordsEveryStep() {
        QuoteDoc e = newCase();
        engine.advance(e.docNo, "测试");
        assertTrue(audit.count() >= 2);
        assertFalse(audit.view(e.docNo).isEmpty());
    }

    @Test void t14_llmAdvisorDegradesWithoutKey() {
        assertFalse(advisor.isEnabled());
        Map<String, Object> r = advisor.advise(Map.of("state", "DRAFT"));
        assertEquals("local-fallback", r.get("source"));
        assertTrue(r.get("readonly").equals(true));
        assertTrue(((String) r.get("text")).contains("状态"));
    }

    @Test void t15_dashboardAndSeed() {
        Map<String, Object> seed = engine.seedDemo();
        assertEquals(4, ((Number) seed.get("created")).intValue());
        assertEquals(4, ((Number) engine.dashboard().get("total")).intValue());
    }
}
