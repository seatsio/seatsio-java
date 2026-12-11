package seatsio;

import com.google.gson.Gson;
import kong.unirest.HttpResponse;
import kong.unirest.UnirestException;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import seatsio.util.UnirestWrapper;
import seatsio.workspaces.Workspace;

import java.io.IOException;
import java.io.InputStream;

import static java.util.UUID.randomUUID;
import static kong.unirest.Unirest.post;

@Execution(ExecutionMode.CONCURRENT)
public class SeatsioClientTest {

    protected User user;
    protected Workspace workspace;
    protected SeatsioClient client;

    @BeforeEach
    public void setup() throws UnirestException {
        TestCompany testCompany = createTestCompany();
        user = testCompany.admin;
        workspace = testCompany.workspace;
        client = seatsioClient(user.secretKey);
    }

    protected SeatsioClient seatsioClient(String secretKey) {
        return new SeatsioClient(secretKey, null, apiUrl());
    }

    protected static String apiUrl() {
        return System.getenv().getOrDefault("API_URL", "http://localhost:9001");
    }

    protected static String apiSecret() {
        return System.getenv().getOrDefault("CORE_V2_API_SECRET", "superSecretSystemApi");
    }

    protected void useTestCompanyWithIdempotencyEnabled() {
        TestCompany testCompany = createTestCompany("{\"idempotencyEnabled\": true}");
        user = testCompany.admin;
        workspace = testCompany.workspace;
        client = seatsioClient(user.secretKey);
    }

    protected String secretKeyOfCompanyWithPriceModifiersEnabled() {
        return createTestCompany("{\"priceModifiersEnabled\": true}").admin.secretKey;
    }

    private TestCompany createTestCompany() throws UnirestException {
        return createTestCompany(null);
    }

    private TestCompany createTestCompany(String settings) throws UnirestException {
        var request = post(apiUrl() + "/system/private/create-test-company")
                .basicAuth(apiSecret(), "");
        HttpResponse<String> response = settings == null ? request.asString() : request.header("Content-Type", "application/json").body(settings).asString();
        if(response.getStatus() >= 400) {
            throw new SeatsioException("Creating test company failed wide code " + response.getStatus());
        }
        return new Gson().fromJson(response.getBody(), TestCompany.class);
    }

    protected String createTestChart() {
        return createTestChart("/sampleChart.json");
    }

    protected String createTestChartWithTables() {
        return createTestChart("/sampleChartWithTables.json");
    }

    protected String createTestChartWithSections() {
        return createTestChart("/sampleChartWithSections.json");
    }

    protected String createTestChartWithErrors() {
        return createTestChart("/sampleChartWithErrors.json");
    }

    protected String createTestChartWithZones() {
        return createTestChart("/sampleChartWithZones.json");
    }

    protected String createTestChartWithFloors() {
        return createTestChart("/sampleChartWithFloors.json");
    }

    protected String createTestChart(String fileName) {
        return createTestChart(fileName, user.secretKey);
    }

    protected String createTestChart(String fileName, String secretKey) {
        String testChartJson = testChartJson(fileName);
        String chartKey = randomUUID().toString();
        UnirestWrapper unirest = new UnirestWrapper(secretKey, null);
        unirest.stringResponse(post(apiUrl() + "/system/public/charts/" + chartKey)
                .body(testChartJson));
        return chartKey;
    }


    private String testChartJson(String fileName) {
        try {
            InputStream testChartJson = SeatsioClientTest.class.getResourceAsStream(fileName);
            return IOUtils.toString(testChartJson, "UTF-8");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
