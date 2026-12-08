package seatsio.events;

import com.google.gson.JsonObject;

import static seatsio.json.JsonObjectBuilder.aJsonObject;

public record PriceModifier(String key, String name, String color) {

    public PriceModifier(String key, String name) {
        this(key, name, null);
    }

    public JsonObject toJson() {
        return aJsonObject()
                .withProperty("key", key)
                .withProperty("name", name)
                .withPropertyIfNotNull("color", color)
                .build();
    }
}
