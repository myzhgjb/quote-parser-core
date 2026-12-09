package com.myzhgjb.quote.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** 报价单状态机：所有流转白名单硬编码，非法流转直接抛异常。 */
public enum QuoteDocState {
    /** 待解析 */
    DRAFT,
    /** 已解析 */
    PARSED,
    /** 校验中 */
    CHECKING,
    /** 已核准 */
    APPROVED,
    /** 已驳回 */
    REJECTED,
    /** 已入账 */
    FILED;;

    private static final Map<QuoteDocState, Set<QuoteDocState>> ALLOWED = new EnumMap<>(QuoteDocState.class);
    static {
        ALLOWED.put(DRAFT, EnumSet.of(PARSED, REJECTED));
        ALLOWED.put(PARSED, EnumSet.of(CHECKING, REJECTED));
        ALLOWED.put(CHECKING, EnumSet.of(APPROVED, REJECTED));
        ALLOWED.put(APPROVED, EnumSet.of(FILED));
        ALLOWED.put(FILED, EnumSet.noneOf(QuoteDocState.class));
        ALLOWED.put(REJECTED, EnumSet.noneOf(QuoteDocState.class));
    }

    public boolean canTransitionTo(QuoteDocState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<QuoteDocState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == FILED || this == REJECTED;
    }

    public QuoteDocState requireTransitionTo(QuoteDocState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }
}
