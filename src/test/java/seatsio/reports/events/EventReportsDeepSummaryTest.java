package seatsio.reports.events;

import org.junit.jupiter.api.Test;
import seatsio.SeatsioClient;
import seatsio.SeatsioClientTest;
import seatsio.events.CreateEventParams;
import seatsio.events.Event;
import seatsio.events.PriceModifier;
import seatsio.seasons.CreateSeasonParams;
import seatsio.seasons.Season;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static seatsio.events.EventObjectInfo.*;

public class EventReportsDeepSummaryTest extends SeatsioClientTest {

    @Test
    public void withSeasonBookingsNotPropagatedCanBeUsedToFetchAReportForAnEventInASeason() {
        String chartKey = createTestChart();
        Season season = client.seasons.create(chartKey, new CreateSeasonParams().numberOfEvents(1));
        Event event = season.events.get(0);
        client.events.book(season.key(), List.of("A-1", "A-2"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.withSeasonBookingsNotPropagated().deepSummaryByStatus(event.key());

        assertThat(report.get(FREE).count()).isEqualTo(232);
    }

    @Test
    public void deepSummaryByStatus() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByStatus(event.key());

        assertThat(report.get(BOOKED).count()).isEqualTo(1);
        assertThat(report.get(BOOKED).bySection().get(NO_SECTION).count()).isEqualTo(1);
        assertThat(report.get(BOOKED).bySection().get(NO_SECTION).byAvailability().get(NOT_AVAILABLE)).isEqualTo(1);
    }

    @Test
    public void deepSummaryByObjectType() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByObjectType(event.key());

        assertThat(report.get("seat").count()).isEqualTo(32);
        assertThat(report.get("seat").bySection().get(NO_SECTION).count()).isEqualTo(32);
        assertThat(report.get("seat").bySection().get(NO_SECTION).byAvailability().get(AVAILABLE)).isEqualTo(32);
    }

    @Test
    public void deepSummaryByCategoryKey() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByCategoryKey(event.key());

        assertThat(report.get("9").count()).isEqualTo(116);
        assertThat(report.get("9").bySection().get(NO_SECTION).count()).isEqualTo(116);
        assertThat(report.get("9").bySection().get(NO_SECTION).byAvailability().get(NOT_AVAILABLE)).isEqualTo(1);
    }

    @Test
    public void deepSummaryByCategoryLabel() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByCategoryLabel(event.key());

        assertThat(report.get("Cat1").count()).isEqualTo(116);
        assertThat(report.get("Cat1").bySection().get(NO_SECTION).count()).isEqualTo(116);
        assertThat(report.get("Cat1").bySection().get(NO_SECTION).byAvailability().get(NOT_AVAILABLE)).isEqualTo(1);
    }

    @Test
    public void deepSummaryBySection() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryBySection(event.key());

        assertThat(report.get(NO_SECTION).count()).isEqualTo(232);
        assertThat(report.get(NO_SECTION).byCategoryLabel().get("Cat1").count()).isEqualTo(116);
        assertThat(report.get(NO_SECTION).byCategoryLabel().get("Cat1").byAvailability().get(NOT_AVAILABLE)).isEqualTo(1);
    }

    @Test
    public void deepSummaryByZone() {
        String chartKey = createTestChartWithZones();
        Event event = client.events.create(chartKey);

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByZone(event.key());

        assertThat(report.get("midtrack").count()).isEqualTo(6032);
        assertThat(report.get("midtrack").byCategoryLabel().get("Mid Track Stand").count()).isEqualTo(6032);
    }

    @Test
    public void deepSummaryByAvailability() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByAvailability(event.key());

        assertThat(report.get(NOT_AVAILABLE).count()).isEqualTo(1);
        assertThat(report.get(NOT_AVAILABLE).byCategoryLabel().get("Cat1").count()).isEqualTo(1);
        assertThat(report.get(NOT_AVAILABLE).byCategoryLabel().get("Cat1").bySection().get(NO_SECTION)).isEqualTo(1);
    }

    @Test
    public void deepSummaryByAvailabilityReason() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByAvailabilityReason(event.key());

        assertThat(report.get(BOOKED).count()).isEqualTo(1);
        assertThat(report.get(BOOKED).byCategoryLabel().get("Cat1").count()).isEqualTo(1);
        assertThat(report.get(BOOKED).byCategoryLabel().get("Cat1").bySection().get(NO_SECTION)).isEqualTo(1);
    }

    @Test
    public void deepSummaryByChannel() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey);
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByChannel(event.key());

        assertThat(report.get(NO_CHANNEL).count()).isEqualTo(232);
        assertThat(report.get(NO_CHANNEL).byCategoryLabel().get("Cat1").count()).isEqualTo(116);
        assertThat(report.get(NO_CHANNEL).byCategoryLabel().get("Cat1").bySection().get(NO_SECTION)).isEqualTo(116);
    }

    @Test
    public void deepSummaryByPriceModifier() {
        String chartKey = createTestChart();
        Event event = client.events.create(chartKey, new CreateEventParams()
                .withPriceModifiers(List.of(new PriceModifier("aisle", "Aisle", "#00AAFF")))
                .withObjectPriceModifiers(Map.of("A-1", "aisle", "A-2", "aisle")));
        client.events.book(event.key(), List.of("A-1"));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByPriceModifier(event.key());

        assertThat(report.get("aisle").count()).isEqualTo(2);
        assertThat(report.get("aisle").bySection().get(NO_SECTION).count()).isEqualTo(2);
        assertThat(report.get("aisle").bySection().get(NO_SECTION).byAvailability().get(NOT_AVAILABLE)).isEqualTo(1);
        assertThat(report.get(NO_PRICE_MODIFIER).count()).isEqualTo(230);
    }

    @Test
    public void deepSummaryContainsByPriceModifierWhenPriceModifiersAreEnabled() {
        String secretKey = secretKeyOfCompanyWithPriceModifiersEnabled();
        SeatsioClient client = seatsioClient(secretKey);
        String chartKey = createTestChart("/sampleChart.json", secretKey);
        Event event = client.events.create(chartKey, new CreateEventParams()
                .withPriceModifiers(List.of(new PriceModifier("aisle", "Aisle", "#00AAFF")))
                .withObjectPriceModifiers(Map.of("A-1", "aisle")));

        Map<String, EventReportDeepSummaryItem> report = client.eventReports.deepSummaryByStatus(event.key());

        assertThat(report.get(FREE).byPriceModifier().get("aisle").count()).isEqualTo(1);
        assertThat(report.get(FREE).byPriceModifier().get("aisle").byCategoryKey()).isEqualTo(Map.of("9", 1));
    }
}
