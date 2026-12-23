package pe.aravello.application.service;

/**
 * How many deliveries a message gets before it is diverted to the failed-message queue.
 *
 * @param maxAttempts deliveries allowed, at least 1
 */
public record RetryPolicy(int maxAttempts) {

    public RetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
    }

    /** A failure on this attempt is final: there will be no other try. */
    public boolean isLastAttempt(long attempt) {
        return attempt >= maxAttempts;
    }

    /**
     * The message was already delivered more times than allowed, without an outcome (for example,
     * a pod died while processing it). It is diverted without being processed again.
     */
    public boolean isExhausted(long attempt) {
        return attempt > maxAttempts;
    }
}
