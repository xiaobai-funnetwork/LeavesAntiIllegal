package dev.leavesantiillegal;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;

/**
 * Detects item stacks that cannot be produced by normal vanilla survival gameplay.
 *
 * <p>The primary signal is {@link Material#isItem()}: technical or block-only materials such as
 * portals, fluids, fire and crop blocks have no item form. The curated list covers creative-only
 * materials that do have an item form, such as trial spawners and vaults.
 */
public final class UnobtainableItemRules {
    private static final List<String> DEFAULT_CREATIVE_ONLY_MATERIALS = List.of(
            "TRIAL_SPAWNER",
            "VAULT"
    );

    private final Set<Material> creativeOnlyMaterials = new HashSet<>();
    private final Set<String> creativeOnlyIds = new HashSet<>();

    public UnobtainableItemRules(FileConfiguration config) {
        List<String> configured = config.isSet("unobtainable-materials")
                ? config.getStringList("unobtainable-materials")
                : DEFAULT_CREATIVE_ONLY_MATERIALS;
        for (String name : configured) {
            if (name == null || name.isBlank()) {
                continue;
            }
            Material material = Material.matchMaterial(name.trim());
            if (material == null) {
                continue;
            }
            creativeOnlyMaterials.add(material);
            creativeOnlyIds.add(normalizeId(material.name()));
        }
    }

    public boolean isUnobtainable(Material material) {
        if (material == null || material.isAir()) {
            return false;
        }
        return !material.isItem() || creativeOnlyMaterials.contains(material);
    }

    public boolean isUnobtainableId(String itemId) {
        if (itemId == null || itemId.isEmpty()) {
            return false;
        }
        String normalized = normalizeId(itemId);
        Material material = Material.matchMaterial(normalized);
        if (material != null && !material.isItem()) {
            return true;
        }
        return creativeOnlyIds.contains(normalized);
    }

    public static String normalizeId(String id) {
        if (id == null) {
            return "";
        }
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        int separator = normalized.indexOf(':');
        return separator >= 0 ? normalized.substring(separator + 1) : normalized;
    }
}
