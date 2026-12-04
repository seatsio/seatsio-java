package seatsio.seasons;

import org.junit.jupiter.api.Test;
import seatsio.SeatsioClientTest;
import seatsio.charts.Chart;
import seatsio.events.Channel;
import seatsio.events.ChannelCreationParams;
import seatsio.events.Event;
import seatsio.events.ForSaleConfig;
import seatsio.events.ForSaleConfigParams;
import seatsio.events.PriceModifier;
import seatsio.events.TableBookingConfig;
import seatsio.events.UpdateEventParams;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.time.temporal.ChronoUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static seatsio.events.EventObjectInfo.NO_PRICE_MODIFIER;
import static seatsio.events.TableBookingMode.BY_SEAT;
import static seatsio.events.TableBookingMode.BY_TABLE;

public class CreateSeasonTest extends SeatsioClientTest {

    @Test
    public void chartKeyIsRequired() {
        String chartKey = createTestChart();

        Season season = client.seasons.create(chartKey);

        assertThat(season.id()).isNotZero();
        assertThat(season.isTopLevelSeason()).isTrue();
        assertThat(season.topLevelSeasonKey()).isNull();
        assertThat(season.key()).isNotNull();
        assertThat(season.partialSeasonKeys).isEmpty();
        assertThat(season.id()).isNotZero();
        assertThat(season.key()).isNotNull();
        assertThat(season.chartKey()).isEqualTo(chartKey);
        assertThat(season.tableBookingConfig()).isEqualTo(TableBookingConfig.inherit());
        assertThat(season.supportsBestAvailable()).isTrue();
        assertThat(season.forSaleConfig()).isNull();
        Instant now = Instant.now();
        assertThat(season.createdOn()).isBetween(now.minus(1, MINUTES), now.plus(1, MINUTES));
        assertThat(season.updatedOn()).isNull();

        assertThat(season.events).isEmpty();
    }

    @Test
    public void keyCanBePassedIn() {
        Chart chart = client.charts.create();

        Season season = client.seasons.create(chart.key(), new CreateSeasonParams().key("aSeason"));

        assertThat(season.key()).isEqualTo("aSeason");
    }

    @Test
    public void nameCanBePassedIn() {
        Chart chart = client.charts.create();

        Season season = client.seasons.create(chart.key(), new CreateSeasonParams().name("aSeason"));

        assertThat(season.name()).isEqualTo("aSeason");
    }

    @Test
    public void numberOfEventsCanBePassedIn() {
        Chart chart = client.charts.create();

        Season season = client.seasons.create(chart.key(), new CreateSeasonParams().key("aSeason").numberOfEvents(2));

        assertThat(season.events).hasSize(2);
    }

    @Test
    public void eventKeysCanBePassedIn() {
        Chart chart = client.charts.create();

        Season season = client.seasons.create(chart.key(), new CreateSeasonParams().key("aSeason").eventKeys(List.of("event1", "event2")));

        assertThat(season.events).extracting(event -> event.key()).containsExactly("event1", "event2");
    }

    @Test
    public void tableBookingConfigCustomCanBePassedIn() {
        String chartKey = createTestChartWithTables();

        Season season = client.seasons.create(chartKey, new CreateSeasonParams().tableBookingConfig(TableBookingConfig.custom(Map.of("T1", BY_TABLE, "T2", BY_SEAT))));

        assertThat(season.key()).isNotNull();
        assertThat(season.tableBookingConfig()).isEqualTo(TableBookingConfig.custom(Map.of("T1", BY_TABLE, "T2", BY_SEAT)));
    }

    @Test
    public void tableBookingConfigInheritCanBePassedIn() {
        String chartKey = createTestChartWithTables();

        Season season = client.seasons.create(chartKey, new CreateSeasonParams().tableBookingConfig(TableBookingConfig.inherit()));

        assertThat(season.key()).isNotNull();
        assertThat(season.tableBookingConfig()).isEqualTo(TableBookingConfig.inherit());
    }

    @Test
    public void channelsCanBePassedIn() {
        String chartKey = createTestChart();
        List<ChannelCreationParams> channels = List.of(
                new ChannelCreationParams("channelKey1", "channel 1", "#FFFF99", 1, Set.of("A-1")),
                new ChannelCreationParams("channelKey2", "channel 2", "#FFFF99", 2, Set.of("A-2"))
        );

        Season season = client.seasons.create(chartKey, new CreateSeasonParams().channels(channels));

        assertThat(season.key()).isNotNull();
        assertThat(season.channels())
                .containsExactly(
                        new Channel("channelKey1", season.channels().get(0).id(), "channel 1", "#FFFF99", 1, Set.of("A-1"), Map.of()),
                        new Channel("channelKey2", season.channels().get(1).id(), "channel 2", "#FFFF99", 2, Set.of("A-2"), Map.of())
                );
    }

    @Test
    public void forSaleConfigCanBePassedIn() {
        String chartKey = createTestChart();
        ForSaleConfigParams params = new ForSaleConfigParams(false, List.of("A-1"), Map.of("GA1", 5), List.of("Cat1"));

        Season season = client.seasons.create(chartKey, new CreateSeasonParams().forSaleConfigParams(params).eventKeys(List.of("event1")));

        ForSaleConfig forSaleConfig = new ForSaleConfig(params.forSale, params.objects, params.areaPlaces, params.categories);
        assertThat(season.forSaleConfig()).isEqualTo(forSaleConfig);

        assertThat(client.events.retrieve("event1").season().forSaleConfig()).isEqualTo(forSaleConfig);
    }

    @Test
    public void forSalePropagatedCanBePassedIn() {
        String chartKey = createTestChart();
        ForSaleConfigParams params = new ForSaleConfigParams(false, List.of("A-1"), null, null);

        Season season = client.seasons.create(chartKey, new CreateSeasonParams().forSalePropagated(false).forSaleConfigParams(params).eventKeys(List.of("event1")));

        assertThat(season.forSalePropagated).isFalse();
        assertThat(client.events.retrieve("event1").season().forSaleConfig()).isNull();
    }

    @Test
    public void priceModifiersCanBePassedIn() {
        String chartKey = createTestChart();

        Season season = client.seasons.create(chartKey, new CreateSeasonParams()
                .withPriceModifiers(List.of(new PriceModifier("aisle", "Aisle", "#00AAFF")))
                .withObjectPriceModifiers(Map.of("A-1", "aisle")));

        assertThat(season.priceModifiers()).containsExactly(new PriceModifier("aisle", "Aisle", "#00AAFF"));
        assertThat(season.objectPriceModifiers()).isEqualTo(Map.of("A-1", "aisle"));
    }

    @Test
    public void eventInSeasonInheritsPriceModifiersAndCanOverrideThem() {
        String chartKey = createTestChart();
        Season season = client.seasons.create(chartKey, new CreateSeasonParams()
                .withPriceModifiers(List.of(new PriceModifier("aisle", "Aisle", "#00AAFF")))
                .withObjectPriceModifiers(Map.of("A-1", "aisle", "A-2", "aisle")));
        Event event = client.seasons.createEvents(season.key(), 1).get(0);

        client.events.update(event.key(), new UpdateEventParams().withObjectPriceModifiers(Map.of("A-2", NO_PRICE_MODIFIER)));

        Event retrievedEvent = client.events.retrieve(event.key());
        assertThat(retrievedEvent.priceModifiers()).containsExactly(new PriceModifier("aisle", "Aisle", "#00AAFF"));
        assertThat(retrievedEvent.objectPriceModifiers()).isEqualTo(Map.of("A-1", "aisle", "A-2", NO_PRICE_MODIFIER));
        assertThat(retrievedEvent.ownObjectPriceModifiers()).isEqualTo(Map.of("A-2", NO_PRICE_MODIFIER));
        assertThat(retrievedEvent.season().objectPriceModifiers()).isEqualTo(Map.of("A-1", "aisle", "A-2", "aisle"));
    }
}
