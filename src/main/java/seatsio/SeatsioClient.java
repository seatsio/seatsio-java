package seatsio;

import java.util.UUID;
import seatsio.charts.Charts;
import seatsio.eventLog.EventLog;
import seatsio.events.Events;
import seatsio.holdTokens.HoldTokens;
import seatsio.reports.charts.ChartReports;
import seatsio.reports.events.EventReports;
import seatsio.reports.usage.UsageReports;
import seatsio.seasons.Seasons;
import seatsio.ticketBuyers.TicketBuyers;
import seatsio.util.UnirestWrapper;
import seatsio.workspaces.Workspaces;

public class SeatsioClient {

    private final String baseUrl;
    private final UnirestWrapper unirest;

    public final Workspaces workspaces;
    public final HoldTokens holdTokens;
    public final Charts charts;
    public final Events events;
    public final Seasons seasons;
    public final EventReports eventReports;
    public final ChartReports chartReports;
    public final UsageReports usageReports;
    public final EventLog eventLog;
    public final TicketBuyers ticketBuyers;

    public SeatsioClient(String secretKey, String workspaceKey, String baseUrl) {
        this(baseUrl, new UnirestWrapper(secretKey, workspaceKey));
    }

    private SeatsioClient(String baseUrl, UnirestWrapper unirest) {
        this.baseUrl = baseUrl;
        this.unirest = unirest;
        this.workspaces = new Workspaces(baseUrl, unirest);
        this.holdTokens = new HoldTokens(baseUrl, unirest);
        this.charts = new Charts(baseUrl, unirest);
        this.events = new Events(baseUrl, unirest);
        this.seasons = new Seasons(baseUrl, unirest, this);
        this.eventReports = new EventReports(baseUrl, unirest);
        this.chartReports = new ChartReports(baseUrl, unirest);
        this.usageReports = new UsageReports(baseUrl, unirest);
        this.eventLog = new EventLog(baseUrl, unirest);
        this.ticketBuyers = new TicketBuyers(baseUrl, unirest);
    }

    public SeatsioClient(Region region, String secretKey, String workspaceKey) {
        this(secretKey, workspaceKey, region.getUrl());
    }

    public SeatsioClient(Region region, String secretKey) {
        this(region, secretKey, null);
    }

    public SeatsioClient maxRetries(int maxRetries) {
        unirest.maxRetries(maxRetries);
        return this;
    }

    /**
     * A client that sends {@code idempotencyKey} with every write (any request other than {@code GET}, {@code HEAD},
     * {@code OPTIONS} or {@code TRACE}). Use it for one operation only. Throws an {@link IllegalArgumentException} unless the key is a v4 UUID.
     */
    public SeatsioClient withIdempotencyKey(UUID idempotencyKey) {
        return new SeatsioClient(baseUrl, unirest.withIdempotencyKey(idempotencyKey));
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void reinitializeHttpConnectionPool() {
        this.unirest.reinitializeHttpConnectionPool();
    }

}
