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
import pe.aravello.domain.model.CustomerRecord;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.rest.apiprocesor.generated.api.ProcessesApi;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessRequest;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessResponse;
import pe.aravello.infrastructure.rest.auth.AccessTokenCache;

import java.time.OffsetDateTime;
import java.util.List;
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
    private static final CustomerRecord RECORD = new CustomerRecord("CUST-1", "12345678", "4111111111111111");
    private static final MessageContext CONTEXT = new MessageContext("m-1", "c-1", 2, ENQUEUED_AT, "{\"name\":\"world\"}");

    @Mock
    ProcessesApi api;
    @Mock
    ApiProcesorProperties properties;
    @Mock
    ApiProcesorProperties.Headers headers;
    @Mock
    AccessTokenCache tokenCache;

    private ApiProcesorRestAdapter adapter;

    @BeforeEach
    void setUp() {
        lenient().when(properties.headers()).thenReturn(headers);
        lenient().when(headers.channelId()).thenReturn("WORKER");
        lenient().when(headers.sourceSystem()).thenReturn("poc-azure-queue");
        lenient().when(tokenCache.token()).thenReturn("t1", "t2");
        adapter = new ApiProcesorRestAdapter(api, properties, tokenCache, () -> REQUEST_ID);
    }

    @Test
    void sendsPathQueryEveryHeaderAndBodyFromTheMessage() {
        Response ok = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(ok);

        adapter.process(CONTEXT, RECORD);

        ArgumentCaptor<ProcessRequest> body = ArgumentCaptor.forClass(ProcessRequest.class);
        verify(api).createProcess(eq("m-1"), eq(2L), eq("Bearer t1"), eq("c-1"), eq("WORKER"), eq(REQUEST_ID),
                eq("poc-azure-queue"), body.capture());
        assertEquals("CUST-1", body.getValue().getCustomerId());
        assertEquals("12345678", body.getValue().getDocumentNumber());
        assertEquals("4111111111111111", body.getValue().getCardNumber());
        assertEquals(ENQUEUED_AT, body.getValue().getEnqueuedAt());
    }

    @Test
    void mapsTheResponseToTheDomain() {
        Response ok = response(ProcessResponse.StatusEnum.REJECTED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(ok);

        ProcessingResult result = adapter.process(CONTEXT, RECORD);

        assertEquals(new ProcessingResult("m-1", "REJECTED", "hello world"), result);
    }

    @Test
    void wrapsHttpErrorsWithTheRequestId() {
        WebApplicationException cause = new WebApplicationException(503);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any())).thenThrow(cause);

        MessageProcessingException e = assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT, RECORD));

        assertSame(cause, e.getCause());
        assertTrue(e.getMessage().contains(REQUEST_ID.toString()));
    }

    @Test
    void responseWithoutStatusIsAFailure() {
        Response noStatus = response(new ProcessResponse().processId("m-1"));
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(noStatus);

        MessageProcessingException e = assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT, RECORD));

        assertInstanceOf(IllegalStateException.class, e.getCause());
    }

    @Test
    void generatesANewRequestIdPerCall() {
        ApiProcesorRestAdapter defaultAdapter = new ApiProcesorRestAdapter(api, properties, tokenCache);
        ArgumentCaptor<UUID> ids = ArgumentCaptor.forClass(UUID.class);
        Response ok = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), ids.capture(), anyString(), any()))
                .thenReturn(ok);

        defaultAdapter.process(CONTEXT, RECORD);
        defaultAdapter.process(CONTEXT, RECORD);

        assertEquals(2, ids.getAllValues().stream().distinct().count());
    }

    @Test
    void unauthorizedDropsTheTokenAndRetriesOnce() {
        Response ok = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenThrow(new WebApplicationException(401))
                .thenReturn(ok);

        ProcessingResult result = adapter.process(CONTEXT, RECORD);

        assertEquals("PROCESSED", result.status());
        verify(tokenCache).invalidate("t1");
        ArgumentCaptor<String> authorization = ArgumentCaptor.forClass(String.class);
        verify(api, times(2)).createProcess(anyString(), anyLong(), authorization.capture(), anyString(), anyString(),
                any(), anyString(), any());
        assertEquals(List.of("Bearer t1", "Bearer t2"), authorization.getAllValues());
    }

    @Test
    void secondUnauthorizedFailsTheAttempt() {
        WebApplicationException unauthorized = new WebApplicationException(401);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any())).thenThrow(unauthorized);

        MessageProcessingException e = assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT, RECORD));

        assertSame(unauthorized, e.getCause());
        verify(tokenCache).invalidate("t1");
        verify(tokenCache).invalidate("t2");
        verify(api, times(2)).createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void otherHttpErrorsAreNotRetried() {
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenThrow(new WebApplicationException(503));

        assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT, RECORD));

        verify(api, times(1)).createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any());
        verify(tokenCache, never()).invalidate(anyString());
    }

    @Test
    void missingTokenFailsTheAttemptWithoutCallingTheApi() {
        when(tokenCache.token()).thenThrow(new IllegalStateException("auth down"));

        assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT, RECORD));

        verify(api, never()).createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void closesTheResponse() {
        Response response = response(ProcessResponse.StatusEnum.PROCESSED);
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any())).thenReturn(response);

        adapter.process(CONTEXT, RECORD);

        verify(response).close();
    }

    @Test
    void closesTheResponseWhenTheBodyIsInvalid() {
        Response response = response(new ProcessResponse().processId("m-1"));
        when(api.createProcess(anyString(), anyLong(), anyString(), anyString(), anyString(), any(), anyString(), any())).thenReturn(response);

        assertThrows(MessageProcessingException.class, () -> adapter.process(CONTEXT, RECORD));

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
