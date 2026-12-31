package dev.unifiedrenderer.integration.scene;

import java.util.LinkedHashMap;
import java.util.Map;

/** Ordered identifier rules from the selected entity.properties and item.properties. */
public record SelectedFeatureIds(Map<String, Integer> entities, Map<String, Integer> items) {
    public SelectedFeatureIds {
        entities = Map.copyOf(entities);
        items = Map.copyOf(items);
    }

    static Map<String, Integer> parse(Map<String, String> properties, String prefix) {
        var ids = new LinkedHashMap<String, Integer>();
        for (var property : properties.entrySet()) {
            if (!property.getKey().startsWith(prefix)) continue;
            int id;
            try {
                id = Integer.parseInt(property.getKey().substring(prefix.length()));
            } catch (NumberFormatException invalid) {
                continue;
            }
            for (String token : property.getValue().strip().split("\\s+")) {
                if (token.isEmpty() || token.indexOf('=') >= 0) continue;
                ids.put(token.indexOf(':') >= 0 ? token : "minecraft:" + token, id);
            }
        }
        return ids;
    }

    public int entity(String id) {
        return entities.getOrDefault(id, -1);
    }

    public int item(String id) {
        return items.getOrDefault(id, -1);
    }
}
