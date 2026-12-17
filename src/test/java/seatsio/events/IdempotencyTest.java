package seatsio.events;

import kong.unirest.HttpRequestWithBody;
import kong.unirest.HttpResponse;
import kong.unirest.JsonNode;
import kong.unirest.Unirest;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import seatsio.SeatsioClient;
import seatsio.SeatsioClientTest;
import seatsio.SeatsioException;
import seatsio.util.UnirestWrapper;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class IdempotencyTest extends SeatsioClientTest {

    @Test
    public void sameKeyReplaysTheResponse() {
        useTestCompanyWithIdempotencyEnabled();
        String chartKey = createTestChart();
        UUID key = UUID.randomUUID();

        HttpResponse<JsonNode> first = createEvent("{\"chartKey\": \"" + chartKey + "\"}", key);
        HttpResponse<JsonNode> second = createEvent("{\"chartKey\": \"" + chartKey + "\"}", key);

        assertThat(second.getBody().getObject().getLong("id")).isEqualTo(first.getBody().getObject().getLong("id"));
        assertThat(second.getBody().getObject().getString("key")).isEqualTo(first.getBody().getObject().getString("key"));
        assertThat(first.getHeaders().getFirst("Idempotency-Key-Status")).isEqualTo("executed");
        assertThat(second.getHeaders().getFirst("Idempotency-Key-Status")).isEqualTo("replayed");
    }

    @Test
    public void sameKeyWithADifferentRequestIsRejected() {
        useTestCompanyWithIdempotencyEnabled();
        String chartKey = createTestChart();
        UUID key = UUID.randomUUID();
        createEvent("{\"chartKey\": \"" + chartKey + "\"}", key);

        HttpResponse<JsonNode> reused = createEvent("{\"chartKey\": \"" + chartKey + "\", \"eventKey\": \"anotherEvent\"}", key);

        assertThat(reused.getBody().getObject().getJSONArray("errors").getJSONObject(0).getString("code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    public void keyIsIgnoredWhenIdempotencyIsNotEnabledForTheCompany() {
        String chartKey = createTestChart();
        UUID key = UUID.randomUUID();

        HttpResponse<JsonNode> first = createEvent("{\"chartKey\": \"" + chartKey + "\"}", key);
        HttpResponse<JsonNode> second = createEvent("{\"chartKey\": \"" + chartKey + "\"}", key);

        assertThat(second.getBody().getObject().getLong("id")).isNotEqualTo(first.getBody().getObject().getLong("id"));
        assertThat(first.getHeaders().getFirst("Idempotency-Key-Status")).isEqualTo("ignored");
    }

    @Test
    public void generatedKeyIsAvailableOnAFailedRequest() {
        useTestCompanyWithIdempotencyEnabled();

        SeatsioException e = assertThrows(SeatsioException.class, () -> client.events.create("unknownChart"));

        assertThat(e.idempotencyKey.version()).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void aLostResponseIsNotRetriedAndHasAnUnknownOutcome(boolean idempotencyEnabled) throws Exception {
        if (idempotencyEnabled) {
            useTestCompanyWithIdempotencyEnabled();
        }
        String chartKey = createTestChart();
        try (MockWebServer proxy = new MockWebServer()) {
            proxy.setDispatcher(forwardingButDroppingTheResponseOfRequest(1));
            proxy.start();
            String proxyUrl = proxy.url("/").toString();
            SeatsioClient clientViaProxy = new SeatsioClient(user.secretKey, null, proxyUrl.substring(0, proxyUrl.length() - 1));

            SeatsioException e = assertThrows(SeatsioException.class, () -> clientViaProxy.events.create(chartKey));

            assertThat(e.outcomeIsUnknown()).isTrue();
            assertThat(proxy.getRequestCount()).isEqualTo(1);
            assertThat(client.events.listAll()).hasSize(1);
        }
    }

    private static Dispatcher forwardingButDroppingTheResponseOfRequest(int requestToDrop) {
        AtomicInteger requests = new AtomicInteger();
        return new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                HttpResponse<String> response = forward(request);
                if (requests.incrementAndGet() == requestToDrop) {
                    return new MockResponse.Builder().onResponseStart(new SocketEffect.CloseSocket()).build();
                }
                MockResponse.Builder reply = new MockResponse.Builder().code(response.getStatus()).body(response.getBody());
                for (String header : List.of("Content-Type", "Idempotency-Key-Status")) {
                    String value = response.getHeaders().getFirst(header);
                    if (!value.isEmpty()) {
                        reply.setHeader(header, value);
                    }
                }
                return reply.build();
            }
        };
    }

    private HttpResponse<JsonNode> createEvent(String body, UUID key) {
        return Unirest.post(apiUrl() + "/events")
                .basicAuth(user.secretKey, "")
                .header("Content-Type", "application/json")
                .header(UnirestWrapper.IDEMPOTENCY_KEY_HEADER, key.toString())
                .body(body)
                .asJson();
    }

    private static HttpResponse<String> forward(RecordedRequest request) {
        HttpRequestWithBody forwarded = Unirest.request(request.getMethod(), apiUrl() + request.getTarget());
        for (String name : request.getHeaders().names()) {
            if (!name.equalsIgnoreCase("host") && !name.equalsIgnoreCase("content-length")) {
                request.getHeaders().values(name).forEach(value -> forwarded.header(name, value));
            }
        }
        return forwarded.body(request.getBody() == null ? "" : request.getBody().utf8()).asString();
    }
}
