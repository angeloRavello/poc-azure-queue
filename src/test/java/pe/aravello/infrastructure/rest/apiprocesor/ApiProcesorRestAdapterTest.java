package pe.aravello.infrastructure.rest.apiprocesor;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.rest.apiprocesor.generated.api.ProcessesApi;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessRequest;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessResponse;
import pe.aravello.infrastructure.rest.auth.AccessTokenCache;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ApiProcesorRestAdapterTest {

    private static final UUID REQUEST_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final OffsetDateTime ENQUEUED_AT = OffsetDateTime.parse("2026-12-22T10:00:00Z");
    private static final MessageContext CONTEXT = new MessageContext("m-1", "c-1", 2, ENQUEUED_AT, "{\"name\":\"world\"}");

    @Mock
    ProcessesApi api;
    @Mock
    ApiProcesorProperties properties;
    @Mock
    AccessTokenCache tokenCache;

    private ApiProcesorRestAdapter adapter;

    @BeforeEach
    void setUp() {
        lenient().when(properties.channelId()).thenReturn("WORKER");
        lenient().when(tokenCache.token()).thenReturn("t1", "t2");
        adapter = new ApiProcesorRestAdapter(api, properties, tokenCache, () -> REQUEST_ID);
    }

    @Test
    void sendsPathQueryHeadersAndBodyFromTheMessage() {
        Response ok = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ok);

        adapter.process(CONTEXT);

        ArgumentCaptor<ProcessRequest> body = ArgumentCaptor.forClass(ProcessRequest.class);
        verify(api).createProcess(eq("m-1"), eq(2L), eq("c-1"), eq("WORKER"), eq(REQUEST_ID), body.capture());
        assertEquals("{\"name\":\"world\"}", body.getValue().getPayload());
        assertEquals(ENQUEUED_AT, body.getValue().getEnqueuedAt());
    }

    @Test
    void mapsTheResponseToTheDomain() {
        Response ok = response(ProcessResponse.StatusEnum.REJECTED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ok);

        ProcessingResult result = adapter.process(CONTEXT);

        assertEquals(new ProcessingResult("m-1", "REJECTED", "hello world"), result);
    }

    @Test
    void wrapsHttpErrorsWithTheRequestId() {
        WebApplicationException cause = new WebApplicationException(503);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any())).thenThrow(cause);

        MessageProcessingException e = assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT));

        assertSame(cause, e.getCause());
        assertTrue(e.getMessage().contains(REQUEST_ID.toString()));
    }

    @Test
    void responseWithoutStatusIsAFailure() {
        Response noStatus = response(new ProcessResponse().processId("m-1"));
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(noStatus);

        MessageProcessingException e = assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT));

        assertInstanceOf(IllegalStateException.class, e.getCause());
    }

    @Test
    void generatesANewRequestIdPerCall() {
        ApiProcesorRestAdapter defaultAdapter = new ApiProcesorRestAdapter(api, properties, tokenCache);
        ArgumentCaptor<UUID> ids = ArgumentCaptor.forClass(UUID.class);
        Response ok = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), ids.capture(), any()))
                .thenReturn(ok);

        defaultAdapter.process(CONTEXT);
        defaultAdapter.process(CONTEXT);

        assertEquals(2, ids.getAllValues().stream().distinct().count());
    }

    @Test
    void unauthorizedDropsTheTokenAndRetriesOnce() {
        Response ok = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any()))
                .thenThrow(new WebApplicationException(401))
                .thenReturn(ok);

        ProcessingResult result = adapter.process(CONTEXT);

        assertEquals("PROCESSED", result.status());
        verify(tokenCache).invalidate("t1");
        verify(api, times(2)).createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void secondUnauthorizedFailsTheAttempt() {
        WebApplicationException unauthorized = new WebApplicationException(401);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any())).thenThrow(unauthorized);

        MessageProcessingException e = assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT));

        assertSame(unauthorized, e.getCause());
        verify(tokenCache).invalidate("t1");
        verify(tokenCache).invalidate("t2");
        verify(api, times(2)).createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void otherHttpErrorsAreNotRetried() {
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any()))
                .thenThrow(new WebApplicationException(503));

        assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT));

        verify(api, times(1)).createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any());
        verify(tokenCache, never()).invalidate(anyString());
    }

    @Test
    void missingTokenFailsTheAttemptWithoutCallingTheApi() {
        when(tokenCache.token()).thenThrow(new IllegalStateException("auth down"));

        assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT));

        verify(api, never()).createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void closesTheResponse() {
        Response response = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any())).thenReturn(response);

        adapter.process(CONTEXT);

        verify(response).close();
    }

    @Test
    void closesTheResponseWhenTheBodyIsInvalid() {
        Response response = response(new ProcessResponse().processId("m-1"));
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), any(), any())).thenReturn(response);

        assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT));

        verify(response).close();
    }

    private static Response response(ProcessResponse.StatusEnum status) {
        return response(new ProcessResponse().processId("m-1").status(status).message("hello world"));
    }

    private static Response response(ProcessResponse body) {
        Response response = mock(Response.class);
        lenient().when(response.getStatus()).thenReturn(200);
        when(response.readEntity(ProcessResponse.class)).thenReturn(body);
        return response;
    }
}
