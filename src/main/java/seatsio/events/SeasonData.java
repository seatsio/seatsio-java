package seatsio.events;

import java.util.Map;

public record SeasonData(ForSaleConfig forSaleConfig, Map<String, String> objectPriceModifiers) {

}
