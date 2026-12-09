package com.myzhgjb.quote.domain;

import com.myzhgjb.quote.statemachine.QuoteDocState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 报价单聚合根：长任务的完整上下文快照，随检查点一起落盘。 */
public class QuoteDoc {
    public String docNo;
    public String supplier;
    public String fileName;
    public long amountCents;
    public String currency;
    public String state = "DRAFT";
    public List<Map<String, Object>> decisions = new ArrayList<>();
    public String runId;
    public int cpSeq;
    public long createdAtMillis;
    public String createdAt;
    public String updatedAt;
    public String lastError;

    public QuoteDoc() {}

    public static QuoteDoc create(String no, Object[] vals) {
        QuoteDoc e = new QuoteDoc();
        e.docNo = no;
        e.supplier = String.valueOf(vals[0]);
        e.fileName = String.valueOf(vals[1]);
        e.amountCents = vals[2] == null ? 0 : ((Number) vals[2]).longValue();
        e.currency = String.valueOf(vals[3]);
        e.state = "DRAFT";
        e.runId = "RUN-" + no;
        e.createdAtMillis = System.currentTimeMillis();
        e.createdAt = Instant.now().toString();
        e.updatedAt = e.createdAt;
        return e;
    }

    public QuoteDocState state() { return QuoteDocState.valueOf(state); }

    public void setState(QuoteDocState next) {
        this.state = next.name();
        this.updatedAt = Instant.now().toString();
    }

    public void touch() { this.updatedAt = Instant.now().toString(); }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("docNo", docNo);
        m.put("supplier", supplier);
        m.put("fileName", fileName);
        m.put("amountCents", amountCents);
        m.put("currency", currency);
        m.put("state", state);
        m.put("decisions", decisions);
        m.put("cpSeq", cpSeq);
        m.put("lastError", lastError);
        m.put("ageSeconds", (System.currentTimeMillis() - createdAtMillis) / 1000);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        return m;
    }
}
