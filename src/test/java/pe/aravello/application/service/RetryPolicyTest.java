package pe.aravello.application.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryPolicyTest {

    private final RetryPolicy policy = new RetryPolicy(3);

    @Test
    void attemptsBeforeTheLimitAreNotLast() {
        assertFalse(policy.isLastAttempt(2));
        assertFalse(policy.isExhausted(2));
    }

    @Test
    void theLimitIsTheLastAttemptButNotExhausted() {
        assertTrue(policy.isLastAttempt(3));
        assertFalse(policy.isExhausted(3));
    }

    @Test
    void aboveTheLimitIsExhausted() {
        assertTrue(policy.isExhausted(4));
    }

    @Test
    void needsAtLeastOneAttempt() {
        assertThrows(IllegalArgumentException.class, () -> new RetryPolicy(0));
    }
}
