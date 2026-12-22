package pe.aravello.infrastructure.rest.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccessTokenRefreshJobTest {

    @Mock
    AccessTokenCache cache;
    @InjectMocks
    AccessTokenRefreshJob job;

    @Test
    void startupAndTicksRefreshWhenDue() {
        job.onStart(null);
        job.refresh();

        verify(cache, times(2)).refreshIfDue();
    }

    @Test
    void failedRefreshDoesNotStopTheScheduler() {
        doThrow(new RuntimeException("auth down")).when(cache).refreshIfDue();
        when(cache.expiresAt()).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> job.onStart(null));
        assertDoesNotThrow(job::refresh);
    }
}
