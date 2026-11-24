package com.fetal.lootr.manager;

import com.fetal.lootr.LootrHolder;
import com.fetal.lootr.LootrPlugin;
import com.fetal.lootr.util.VersionCompat;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.DoubleChest;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.LootContext;
import org.bukkit.loot.LootTable;
import org.bukkit.loot.Lootable;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class LootManager {

    private static final UUID SHARED_LOOT_ID = UUID.fromString("00000000-0000-0000-0000-000000000000");
    private static final long MILLIS_PER_HOUR = 60L * 60L * 1000L;

    private final LootrPlugin plugin;
    private final Map<String, ChestData> registeredChests = new ConcurrentHashMap<>();
    private final Map<String, Map<UUID, ItemStack[]>> playerLoot = new ConcurrentHashMap<>();
    private final Map<String, Map<UUID, Long>> playerLootGeneratedAt = new ConcurrentHashMap<>();

    public LootManager(LootrPlugin plugin) {
        this.plugin = plugin;
    }

    // Location helpers
    public String toKey(Location loc) {
        if (loc == null || loc.getWorld() == null) return "unknown,0,0,0";
        return formatLocationKey(normalizeChestLocation(loc));
    }

    private String formatLocationKey(Location loc) {
        return loc.getWorld().getName() + "," + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ();
    }

    private Location normalizeChestLocation(Location loc) {
        Block block = loc.getBlock();
        if (!(block.getState() instanceof Chest chest)) return loc;

        InventoryHolder holder = chest.getInventory().getHolder();
        if (!(holder instanceof DoubleChest doubleChest)) return loc;

        InventoryHolder left = doubleChest.getLeftSide();
        InventoryHolder right = doubleChest.getRightSide();
        if (!(left instanceof Chest leftChest) || !(right instanceof Chest rightChest)) return loc;

        Location leftLoc = leftChest.getLocation();
        Location rightLoc = rightChest.getLocation();
        return compareLocations(leftLoc, rightLoc) <= 0 ? leftLoc : rightLoc;
    }

    private int compareLocations(Location a, Location b) {
        int worldCmp = a.getWorld().getName().compareTo(b.getWorld().getName());
        if (worldCmp != 0) return worldCmp;
        if (a.getBlockX() != b.getBlockX()) return Integer.compare(a.getBlockX(), b.getBlockX());
        if (a.getBlockY() != b.getBlockY()) return Integer.compare(a.getBlockY(), b.getBlockY());
        return Integer.compare(a.getBlockZ(), b.getBlockZ());
    }

    private Location toLocation(String key) {
        try {
            String[] parts = key.split(",");
            World world = Bukkit.getWorld(parts[0]);
            if (world == null) return null;
            return new Location(world, Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // Registration
    public void registerChest(String key, String lootTableKey, long seed, int invSize) {
        registeredChests.put(key, new ChestData(lootTableKey, seed, invSize));
    }

    public void unregisterChest(String key) {
        registeredChests.remove(key);
        playerLoot.remove(key);
        playerLootGeneratedAt.remove(key);
    }

    public boolean isRegistered(String key) {
        return registeredChests.containsKey(key);
    }

    // Per-player loot
    public Inventory getOrCreateLoot(String chestKey, Player player) {
        ChestData data = registeredChests.get(chestKey);
        if (data == null) return null;

        UUID storageId = getStorageId(player.getUniqueId());
        LootrHolder holder = new LootrHolder(chestKey, player.getUniqueId(), storageId);
        Inventory inventory = VersionCompat.createInventory(holder, data.invSize, plugin.getInventoryTitle());
        holder.setInventory(inventory);

        long now = System.currentTimeMillis();
        Map<UUID, ItemStack[]> chestMap = playerLoot.get(chestKey);
        boolean hasSavedLoot = chestMap != null && chestMap.containsKey(storageId);

        if (hasSavedLoot && !isLootExpired(chestKey, storageId, now)) {
            ItemStack[] saved = chestMap.get(storageId);
            ItemStack[] contents = new ItemStack[data.invSize];
            for (int i = 0; i < Math.min(saved.length, data.invSize); i++) {
                contents[i] = saved[i] != null ? saved[i].clone() : null;
            }
            inventory.setContents(contents);
        } else {
            if (hasSavedLoot) removePlayerLootEntry(chestKey, storageId);

            long generatedAt = now;
            if (!generateLoot(inventory, data, chestKey, player, storageId, generatedAt)) {
                return null;
            }

            savePlayerLoot(chestKey, storageId, inventory.getContents());
            playerLootGeneratedAt.computeIfAbsent(chestKey, ignored -> new ConcurrentHashMap<>())
                    .put(storageId, generatedAt);
        }

        return inventory;
    }

    public UUID getStorageId(UUID playerUUID) {
        return plugin.isPerPlayerLoot() ? playerUUID : SHARED_LOOT_ID;
    }

    private boolean isLootExpired(String chestKey, UUID storageId, long now) {
        int refreshHours = plugin.getLootRefreshHours();
        if (refreshHours <= 0) return false;

        Map<UUID, Long> timestamps = playerLootGeneratedAt.get(chestKey);
        Long generatedAt = timestamps == null ? null : timestamps.get(storageId);
        return generatedAt != null && now - generatedAt >= refreshHours * MILLIS_PER_HOUR;
    }

    private void removePlayerLootEntry(String chestKey, UUID storageId) {
        Map<UUID, ItemStack[]> items = playerLoot.get(chestKey);
        if (items != null) {
            items.remove(storageId);
            if (items.isEmpty()) playerLoot.remove(chestKey, items);
        }

        Map<UUID, Long> timestamps = playerLootGeneratedAt.get(chestKey);
        if (timestamps != null) {
            timestamps.remove(storageId);
            if (timestamps.isEmpty()) playerLootGeneratedAt.remove(chestKey, timestamps);
        }
    }

    public long getLootRefreshAt(String chestKey, UUID playerUUID) {
        int refreshHours = plugin.getLootRefreshHours();
        if (refreshHours <= 0) return 0L;

        Map<UUID, Long> timestamps = playerLootGeneratedAt.get(chestKey);
        if (timestamps == null) return 0L;
        Long generatedAt = timestamps.get(getStorageId(playerUUID));
        return generatedAt == null ? 0L : generatedAt + refreshHours * MILLIS_PER_HOUR;
    }

    private boolean generateLoot(Inventory inventory, ChestData data, String chestKey,
                                 Player player, UUID storageId, long generatedAt) {
        try {
            NamespacedKey lootTableKey = NamespacedKey.fromString(data.lootTableKey);
            if (lootTableKey == null) {
                plugin.getLogger().warning("Invalid loot table key for " + chestKey + ": " + data.lootTableKey);
                return false;
            }

            LootTable lootTable = Bukkit.getLootTable(lootTableKey);
            if (lootTable == null) {
                plugin.getLogger().warning("Missing loot table for " + chestKey + ": " + data.lootTableKey);
                return false;
            }

            Location lootLocation = toLocation(chestKey);
            if (lootLocation == null) lootLocation = player.getLocation();

            LootContext context = buildLootContext(lootLocation, player);
            lootTable.fillInventory(inventory, createLootRandom(data, chestKey, storageId, generatedAt), context);
            return true;
        } catch (Exception ex) {
            String message = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            if (!isRecoverableLootContextFailure(message)) {
                plugin.getLogger().warning("Failed to generate loot for " + chestKey
                        + " using " + data.lootTableKey + ": " + message);
            }
            return false;
        }
    }

    private LootContext buildLootContext(Location lootLocation, Player player) {
        LootContext.Builder builder = new LootContext.Builder(lootLocation).luck(getPlayerLuck(player));

        try {
            builder.lootedEntity(player);
        } catch (NoSuchMethodError | NoClassDefFoundError ignored) {
            // Compatibility fallback for APIs that do not expose this builder method.
        }

        try {
            builder.killer(player);
        } catch (NoSuchMethodError | NoClassDefFoundError ignored) {
            // Compatibility fallback for APIs that do not expose this builder method.
        }

        return builder.build();
    }

    private boolean isRecoverableLootContextFailure(String message) {
        return message != null && message.contains("Missing required parameters");
    }

    private Random createLootRandom(ChestData data, String chestKey, UUID storageId, long generatedAt) {
        long seed = data.seed != 0L ? data.seed : chestKey.hashCode();
        seed = (31L * seed) ^ storageId.getMostSignificantBits();
        seed = (31L * seed) ^ storageId.getLeastSignificantBits();
        // Include the generation time so an administrative reset or timed refresh
        // produces a fresh loot roll instead of repeating the previous one.
        seed = (31L * seed) ^ generatedAt;
        return new Random(seed);
    }

    private float getPlayerLuck(Player player) {
        AttributeInstance attribute = player.getAttribute(Attribute.LUCK);
        return attribute != null ? (float) attribute.getValue() : 0.0f;
    }

    public void savePlayerLoot(String chestKey, UUID storageId, ItemStack[] contents) {
        ItemStack[] cloned = new ItemStack[contents.length];
        for (int i = 0; i < contents.length; i++) {
            cloned[i] = contents[i] != null ? contents[i].clone() : null;
        }
        playerLoot.computeIfAbsent(chestKey, ignored -> new ConcurrentHashMap<>()).put(storageId, cloned);
    }

    public boolean hasPlayerLooted(String chestKey, UUID playerUUID) {
        Map<UUID, ItemStack[]> map = playerLoot.get(chestKey);
        UUID storageId = getStorageId(playerUUID);
        return map != null && map.containsKey(storageId)
                && !isLootExpired(chestKey, storageId, System.currentTimeMillis());
    }

    // Stats
    public int getRegisteredChestCount() {
        return registeredChests.size();
    }

    public int getTotalPlayerEntries() {
        int count = 0;
        for (Map<UUID, ItemStack[]> map : playerLoot.values()) count += map.size();
        return count;
    }

    public int getPlayersLootedCount(String chestKey) {
        Map<UUID, ItemStack[]> map = playerLoot.get(chestKey);
        if (map == null) return 0;

        int count = 0;
        long now = System.currentTimeMillis();
        for (UUID storageId : map.keySet()) {
            if (!isLootExpired(chestKey, storageId, now)) count++;
        }
        return count;
    }

    public String getChestLootTable(String chestKey) {
        ChestData data = registeredChests.get(chestKey);
        return data != null ? data.lootTableKey : "Unknown";
    }

    public Set<String> getAllChestKeys() {
        return new HashSet<>(registeredChests.keySet());
    }

    // Clear / reset
    public int clearAllPlayerData() {
        int count = getTotalPlayerEntries();
        playerLoot.clear();
        playerLootGeneratedAt.clear();
        return count;
    }

    public int clearPlayerData(UUID playerUUID) {
        int count = 0;
        UUID storageId = getStorageId(playerUUID);

        for (Map.Entry<String, Map<UUID, ItemStack[]>> entry : playerLoot.entrySet()) {
            Map<UUID, ItemStack[]> items = entry.getValue();
            if (items.remove(storageId) != null) count++;
            if (items.isEmpty()) playerLoot.remove(entry.getKey(), items);

            Map<UUID, Long> timestamps = playerLootGeneratedAt.get(entry.getKey());
            if (timestamps != null) {
                timestamps.remove(storageId);
                if (timestamps.isEmpty()) playerLootGeneratedAt.remove(entry.getKey(), timestamps);
            }
        }
        return count;
    }

    public int resetChest(String chestKey) {
        Map<UUID, ItemStack[]> map = playerLoot.remove(chestKey);
        playerLootGeneratedAt.remove(chestKey);
        return map != null ? map.size() : 0;
    }

    public boolean restoreVanillaLoot(String chestKey) {
        ChestData data = registeredChests.get(chestKey);
        if (data == null) return false;

        NamespacedKey lootTableKey = NamespacedKey.fromString(data.lootTableKey);
        if (lootTableKey == null) return false;

        LootTable lootTable = Bukkit.getLootTable(lootTableKey);
        if (lootTable == null) return false;

        Location location = toLocation(chestKey);
        if (location == null) return false;

        Lootable lootable = findLootableAt(location);
        if (lootable == null) return false;

        lootable.setLootTable(lootTable);
        lootable.setSeed(data.seed);

        BlockState state = location.getBlock().getState();
        if (state instanceof Lootable) return state.update(true, false);
        return true;
    }

    private Lootable findLootableAt(Location location) {
        BlockState state = location.getBlock().getState();
        if (state instanceof Lootable lootable) return lootable;
        if (location.getWorld() == null) return null;

        for (Entity entity : location.getWorld().getNearbyEntities(location, 0.5, 0.5, 0.5)) {
            if (entity instanceof Lootable lootable
                    && entity.getLocation().getBlockX() == location.getBlockX()
                    && entity.getLocation().getBlockY() == location.getBlockY()
                    && entity.getLocation().getBlockZ() == location.getBlockZ()) {
                return lootable;
            }
        }
        return null;
    }

    // Particles with shop exclusion
    public void spawnParticles() {
        Particle particleType;
        try {
            particleType = Particle.valueOf(plugin.getParticleType());
        } catch (IllegalArgumentException ex) {
            particleType = Particle.HAPPY_VILLAGER;
        }

        for (String chestKey : registeredChests.keySet()) {
            Location location = toLocation(chestKey);
            if (location == null || location.getWorld() == null) continue;
            if (!location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) continue;

            if (plugin.isParticlesExcludeShops()) {
                Block block = location.getBlock();
                boolean isShop = false;
                for (String metadata : plugin.getMetadataBlacklist()) {
                    if (block.hasMetadata(metadata)) {
                        isShop = true;
                        break;
                    }
                }
                if (isShop) continue;
            }

            if (plugin.isParticlesOnlyUnlooted()) {
                boolean anyUnlooted = false;
                for (Player player : location.getWorld().getPlayers()) {
                    if (player.getLocation().distanceSquared(location) < 2500
                            && !hasPlayerLooted(chestKey, player.getUniqueId())) {
                        anyUnlooted = true;
                        break;
                    }
                }
                if (!anyUnlooted) continue;
            }

            location.getWorld().spawnParticle(particleType,
                    location.getBlockX() + 0.5, location.getBlockY() + 1.2, location.getBlockZ() + 0.5,
                    3, 0.3, 0.2, 0.3, 0);
        }
    }

    // Persistence - load. Files created by older versions do not have generatedAt;
    // those entries receive a fresh timestamp so enabling refresh cannot wipe them on upgrade.
    public void loadData() {
        registeredChests.clear();
        playerLoot.clear();
        playerLootGeneratedAt.clear();

        File chestsFile = new File(plugin.getDataFolder(), "chests.yml");
        if (chestsFile.exists()) {
            YamlConfiguration config = YamlConfiguration.loadConfiguration(chestsFile);
            for (String yamlKey : config.getKeys(false)) {
                String chestKey = yamlKey.replace("|", ",");
                String lootTable = config.getString(yamlKey + ".lootTable");
                long seed = config.getLong(yamlKey + ".seed", 0L);
                int size = config.getInt(yamlKey + ".size", 27);
                if (lootTable != null) registeredChests.put(chestKey, new ChestData(lootTable, seed, size));
            }
        }
        plugin.getLogger().info("Loaded " + registeredChests.size() + " chests.");

        File playerDir = new File(plugin.getDataFolder(), "playerdata");
        if (!playerDir.exists() || !playerDir.isDirectory()) return;

        File[] files = playerDir.listFiles((dir, name) -> name.endsWith(".yml"));
        if (files == null) return;

        int count = 0;
        long legacyTimestamp = System.currentTimeMillis();
        for (File file : files) {
            String uuidText = file.getName().substring(0, file.getName().length() - 4);
            UUID storageId;
            try {
                storageId = UUID.fromString(uuidText);
            } catch (IllegalArgumentException ex) {
                continue;
            }

            YamlConfiguration config = YamlConfiguration.loadConfiguration(file);
            for (String yamlKey : config.getKeys(false)) {
                String chestKey = yamlKey.replace("|", ",");
                @SuppressWarnings("unchecked")
                List<ItemStack> items = (List<ItemStack>) config.getList(yamlKey + ".items");
                if (items == null) continue;

                playerLoot.computeIfAbsent(chestKey, ignored -> new ConcurrentHashMap<>())
                        .put(storageId, items.toArray(new ItemStack[0]));
                long generatedAt = config.getLong(yamlKey + ".generatedAt", legacyTimestamp);
                playerLootGeneratedAt.computeIfAbsent(chestKey, ignored -> new ConcurrentHashMap<>())
                        .put(storageId, generatedAt);
                count++;
            }
        }
        plugin.getLogger().info("Loaded " + count + " player entries.");
    }

    // Persistence - save
    public synchronized void saveAllData() {
        plugin.getDataFolder().mkdirs();

        File chestsFile = new File(plugin.getDataFolder(), "chests.yml");
        YamlConfiguration chestsConfig = new YamlConfiguration();
        for (Map.Entry<String, ChestData> entry : registeredChests.entrySet()) {
            String yamlKey = entry.getKey().replace(",", "|");
            chestsConfig.set(yamlKey + ".lootTable", entry.getValue().lootTableKey);
            chestsConfig.set(yamlKey + ".seed", entry.getValue().seed);
            chestsConfig.set(yamlKey + ".size", entry.getValue().invSize);
        }
        try {
            chestsConfig.save(chestsFile);
        } catch (IOException ex) {
            plugin.getLogger().severe("Failed to save chests.yml: " + ex.getMessage());
        }

        // Snapshot live data before serializing it. The maps are concurrent because the
        // periodic save runs asynchronously while inventory-close events update entries.
        Map<UUID, Map<String, ItemStack[]>> byPlayer = new HashMap<>();
        Map<UUID, Map<String, Long>> timestampsByPlayer = new HashMap<>();
        for (Map.Entry<String, Map<UUID, ItemStack[]>> chestEntry : playerLoot.entrySet()) {
            String chestKey = chestEntry.getKey();
            Map<UUID, Long> chestTimestamps = playerLootGeneratedAt.getOrDefault(chestKey, Collections.emptyMap());

            for (Map.Entry<UUID, ItemStack[]> playerEntry : chestEntry.getValue().entrySet()) {
                UUID storageId = playerEntry.getKey();
                ItemStack[] source = playerEntry.getValue();
                ItemStack[] snapshot = new ItemStack[source.length];
                for (int i = 0; i < source.length; i++) {
                    snapshot[i] = source[i] == null ? null : source[i].clone();
                }
                byPlayer.computeIfAbsent(storageId, ignored -> new HashMap<>()).put(chestKey, snapshot);

                Long generatedAt = chestTimestamps.get(storageId);
                if (generatedAt != null) {
                    timestampsByPlayer.computeIfAbsent(storageId, ignored -> new HashMap<>())
                            .put(chestKey, generatedAt);
                }
            }
        }

        File playerDir = new File(plugin.getDataFolder(), "playerdata");
        if (!playerDir.exists() && !playerDir.mkdirs()) {
            plugin.getLogger().severe("Could not create playerdata directory.");
            return;
        }

        Set<String> filesToKeep = new HashSet<>();
        long missingTimestampFallback = System.currentTimeMillis();
        for (Map.Entry<UUID, Map<String, ItemStack[]>> playerEntry : byPlayer.entrySet()) {
            String fileName = playerEntry.getKey() + ".yml";
            filesToKeep.add(fileName);
            File file = new File(playerDir, fileName);
            YamlConfiguration config = new YamlConfiguration();
            Map<String, Long> timestamps = timestampsByPlayer.getOrDefault(playerEntry.getKey(), Collections.emptyMap());

            for (Map.Entry<String, ItemStack[]> chestEntry : playerEntry.getValue().entrySet()) {
                String yamlKey = chestEntry.getKey().replace(",", "|");
                config.set(yamlKey + ".items", Arrays.asList(chestEntry.getValue()));
                config.set(yamlKey + ".generatedAt", timestamps.getOrDefault(chestEntry.getKey(), missingTimestampFallback));
            }

            try {
                config.save(file);
            } catch (IOException ex) {
                // Keep the previous file if this save fails; do not delete it in cleanup below.
                plugin.getLogger().severe("Failed to save player data for " + playerEntry.getKey() + ": " + ex.getMessage());
            }
        }

        // Remove stale UUID data files after a successful live-state snapshot. Without this,
        // /lootr clear can appear to work until a restart reloads the old YAML entries.
        File[] existingFiles = playerDir.listFiles((dir, name) -> name.endsWith(".yml"));
        if (existingFiles != null) {
            for (File file : existingFiles) {
                String name = file.getName();
                if (filesToKeep.contains(name)) continue;

                String uuidText = name.substring(0, name.length() - 4);
                try {
                    UUID.fromString(uuidText);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }

                if (!file.delete()) {
                    plugin.getLogger().warning("Could not remove stale player data file: " + name);
                }
            }
        }
    }

    private static class ChestData {
        final String lootTableKey;
        final long seed;
        final int invSize;

        ChestData(String lootTableKey, long seed, int invSize) {
            this.lootTableKey = lootTableKey;
            this.seed = seed;
            this.invSize = invSize;
        }
    }
}
