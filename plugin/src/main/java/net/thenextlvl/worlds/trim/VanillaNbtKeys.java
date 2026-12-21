package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;

import java.util.Set;

/**
 * Known vanilla and server-software (Paper/Spigot/Bukkit) NBT keys extracted from Minecraft/Paper 26.x
 * plus common legacy keys. Any key outside these sets is treated as custom plugin/mod data
 * (for example written via NBT-API or direct NMS access rather than {@code PublicBukkitValues}).
 */
@NullMarked
public final class VanillaNbtKeys {
    private VanillaNbtKeys() {
    }

    /**
     * Known chunk root keys (and legacy {@code Level} wrapper keys).
     */
    public static final Set<String> CHUNK_KEYS = Set.of(
            "DataVersion", "xPos", "yPos", "zPos", "Status", "status", "target_status",
            "LastUpdate", "InhabitedTime", "sections", "Sections",
            "block_entities", "TileEntities", "block_ticks", "fluid_ticks",
            "TileTicks", "LiquidTicks", "ToBeTicked", "PostProcessing",
            "Heightmaps", "structures", "Structures", "Starts", "starts",
            "References", "references", "blending_data", "below_zero_retrogen",
            "retrogen", "UpgradeData", "isLightOn", "carving_mask", "carving_masks",
            "Lights", "Entities", "entities", "biomes", "Biomes", "noise_biomes",
            "Level", "starlight.light_version", "ChunkBukkitValues",
            "StructureBukkitValues", "Paper.ignoreWorldDataVersion",
            "Paper.PersistentDataContainer"
    );

    /**
     * Known vanilla and Paper block entity keys.
     */
    public static final Set<String> BLOCK_ENTITY_KEYS = Set.of(
            "Age", "align_items_to_bottom", "allow_op_features", "author", "auto",
            "back_text", "bees", "Book", "BrewTime", "Bukkit.MaxEntities",
            "BurnTime", "Color", "Command", "components", "conditionMet", "config",
            "cooking_time_spent", "cooking_total_time", "CookingTimes", "CookingTotalTimes",
            "CookTime", "CookTimeTotal", "countdown", "crafting_ticks_remaining",
            "creaking", "cursors", "custom_name", "CustomName", "data", "Delay",
            "disabled_slots", "errors", "ExactTeleport", "exit_portal",
            "final_state", "flower_pos", "front_text", "Fuel", "GlowingText",
            "hit_direction", "id", "ignore_entities", "ignoreEntities", "integrity", "is_waxed",
            "item", "Items", "items_to_drop_when_ominous", "joint", "keepPacked", "last_interacted_slot",
            "last_vibration_frequency", "LastExecution", "LastOutput", "Levels",
            "listener", "lit_time_remaining", "lit_total_time", "Lock", "lock",
            "LootTable", "LootTableSeed", "loot_tables_to_eject", "MaxNearbyEntities", "MaxSpawnDelay",
            "message", "metadata", "min_ticks_in_hive", "MinSpawnDelay", "mirror", "mode", "name",
            "normal_config", "note_block_sound", "ominous_config", "OutputSignal", "Page",
            "Paper.CookSpeedMultiplier", "Paper.ListenerRange", "Paper.Range",
            "Paper.StopCooking", "patterns", "placement_priority",
            "playlist_position", "pool", "Pos", "posX", "posY", "posZ",
            "powered", "Primary", "primary_effect", "profile",
            "PublicBukkitValues", "RecipesUsed", "RecordItem", "record_item",
            "required_player_range", "RequiredPlayerRange", "rotation", "Secondary", "secondary_effect",
            "seed", "selection_priority", "server_data", "shared_data", "sherds",
            "showair", "showboundingbox", "simultaneous_mobs", "simultaneous_mobs_added_per_player",
            "sizeX", "sizeY", "sizeZ",
            "spawn_data", "spawn_potentials", "spawn_range", "SpawnCount", "SpawnData",
            "SpawnPotentials", "SpawnRange", "speed_multiplier", "strict",
            "SuccessCount", "target", "target_cooldown_length", "Text1", "Text2", "Text3", "Text4",
            "ticks_between_spawn", "ticks_in_hive", "ticks_since_song_started", "total_brew_time", "total_fuel",
            "total_mobs", "total_mobs_added_per_player",
            "TotalTime", "TrackOutput", "TransferCooldown", "triggered",
            "UpdateLastExecution", "warning_level", "x", "y", "z"
    );

    /**
     * Known vanilla and Paper/Spigot/Bukkit entity keys.
     */
    public static final Set<String> ENTITY_KEYS = Set.of(
            "AbsorptionAmount", "acceleration_power", "active_effects", "ActiveEffects",
            "age", "Age", "AgeLocked", "age_locked", "Air", "alignment", "anchor_pos", "anger",
            "anger_end_time", "AngerTime", "angry_at", "ArmorDropChances", "ArmorItems",
            "AssignProfessionWhenSpawned", "AttachFace", "attack", "AttackTick", "attributes", "Attributes",
            "background", "BatFlags", "beam_target", "billboard", "block_pos",
            "block_state", "BlockState", "Body", "boost_time", "boost_time_total", "boosting",
            "bound_pos", "Brain", "Bred", "brightness",
            "Bukkit.Aware", "Bukkit.BarterList", "Bukkit.expToDrop", "Bukkit.InterestList",
            "Bukkit.invisible", "Bukkit.MaxAirSupply", "Bukkit.MaxDomestication",
            "Bukkit.MaxHealth", "Bukkit.persist", "Bukkit.updateLevel",
            "Bukkit.visibleByDefault", "BukkitValues", "can_break", "CanBreakDoors",
            "CancelDrop", "CanJoinRaid", "CannotBeHunted", "CannotEnterHiveTicks",
            "CannotHunt", "CanPickUpLoot", "carriedBlockState", "Chested", "ChestedHorse",
            "CollarColor", "Color", "color", "ConversionPlayer", "ConversionTime",
            "Count", "crit", "CropsGrownSincePollination", "Crouching",
            "current_explosion_impact_pos", "current_impulse_context_reset_grace_time",
            "custom_particle", "CustomName", "CustomNameVisible", "CustomPotionEffects",
            "damage", "dangerous", "DarkTicksRemaining", "data", "DealtDamage",
            "DeathLootTable", "DeathLootTableSeed", "DeathTime", "default_background",
            "description", "DespawnDelay", "Dir", "DisabledSlots", "DisplayOffset",
            "DisplayState", "DragonDeathTime", "DragonPhase", "drop_chances", "DropItem", "DrownedConversionTime",
            "DuplicationCooldown", "Duration", "DurationOnUse", "EatingHaystack",
            "EggLayTime", "Enabled", "equipment", "explosion_power",
            "explosion_speed_factor", "ExplosionPower", "ExplosionRadius",
            "Facing", "facing", "fall_distance", "FallDistance", "FallFlying",
            "FallHurtAmount", "FallHurtMax", "Fire", "FireworksItem", "Fixed",
            "FlippedRotation", "flower_pos", "FoodLevel", "ForcedAge", "FreezingTime",
            "from_bucket", "FromBucket", "FrostbiteConversionTime", "Fuel", "Fuse", "fuse",
            "glow_color_override", "Glowing", "Gossips", "GotFish", "groups_spawned",
            "HandDropChances", "HandItems", "has_egg", "HasBeenShot", "HasLeftHorn",
            "HasNectar", "HasRightHorn", "HasStung", "HasTicked", "HasVisualFire",
            "Head", "Health", "height", "heroes_of_the_village", "hidden_layers", "HiddenGene", "hide_description",
            "hive_pos", "home_pos", "home_radius", "HuntingCooldown", "HurtByTimestamp", "HurtEntities",
            "HurtTime", "id", "ignited", "immovable", "inBlockState", "inGround",
            "InLove", "interaction", "interpolation_duration", "Inventory",
            "Invisible", "Invul", "Invulnerable", "invulnerable_time", "InWaterTime",
            "IsBaby", "IsChickenJockey", "IsImmuneToZombification", "IsScreamingGoat",
            "Item", "item", "item_based_steering", "item_display", "ItemDropChance",
            "ItemRotation", "Items", "Johnny", "last_hurt_by_mob", "last_hurt_by_mob_timestamp",
            "last_hurt_by_player_memory_time",
            "LastGossipDecay", "LastPoseTick", "LastRestock", "leash", "Leash",
            "LeftArm", "LeftHanded", "LeftLeg", "LeftOwner", "Life", "life", "life_ticks", "Lifetime",
            "LifeTime", "line_width", "listener", "locator_bar_icon", "LootTable",
            "LootTableSeed", "main_hand", "MainGene", "Marker", "Moistness",
            "MoreCarrotTicks", "Motion", "next_mob_spawns_at", "next_weather_age",
            "NoAI", "NoBasePlate", "NoGravity", "Offers", "OnGround", "Owner",
            "OwnerUUID", "Paper.AutoExpire", "Paper.CanTickOverride", "Paper.canWander",
            "Paper.DespawnInPeacefulOverride", "Paper.ExpData", "Paper.FireOverride",
            "Paper.FreezeLock", "Paper.FrictionState", "Paper.FromMobSpawner",
            "Paper.FromNetherPortal", "Paper.GeneratedByDragonFight", "Paper.Origin",
            "Paper.OriginWorld", "Paper.ShouldBurnInDay", "Paper.SpawningEntity",
            "Paper.SpawnReason", "Passengers", "patrol_target", "PatrolLeader",
            "Patrolling", "Peek", "PersistenceRequired", "pickup", "pickup_timer",
            "PickupDelay", "PierceLevel", "PlayerCreated", "PortalCooldown", "Pos", "post_raid_ticks",
            "Pose", "pose", "potion_contents", "potion_duration_scale", "powered",
            "profile", "PuffState", "Pumpkin", "PushX", "PushZ", "RabbitType",
            "Radius", "RadiusOnUse", "RadiusPerTick", "raid_omen_level", "RaidId", "raids", "ReapplicationDelay",
            "response", "RestocksToday", "RightArm", "RightLeg", "RoarTick", "Rotation", "Saddle", "SaddleItem",
            "Score", "scute_time", "see_through", "shadow", "shadow_radius",
            "shadow_strength", "shake", "sheared", "Sheared", "ShotAtAngle",
            "ShowArms", "ShowBottom", "Silent", "Sitting", "sitting_damage_received",
            "Size", "size", "SkeletonTrap", "SkeletonTrapTime", "Sleeping",
            "sleeping_pos", "slot_drop_chances", "Small", "sound_variant", "SoundEvent",
            "spawn_item_after_ticks", "SpawningEntity", "SpellTicks",
            "Spigot.ticksLived", "start_interpolation", "state", "Steps",
            "stew_effects", "still_timeout", "StrayConversionTime", "Strength", "StunTick", "Tags", "Tame", "Tamed",
            "Target", "Team", "teleport_duration", "Temper", "text", "text_opacity", "Thrower",
            "ticks_since_last_hurt_by_mob", "TicksFrozen", "TicksSincePollination",
            "TileEntityData", "Time", "TimeInOverworld", "transformation",
            "Trusted", "Trusting", "TXD", "TYD", "type", "Type", "TZD",
            "UUID", "Value", "variant", "Variant", "view_range", "VillagerData",
            "VillagerDataFinalized", "WaitTime", "wander_target", "Warmup",
            "wasOnGround", "Wave", "weapon", "weather_state", "width",
            "WorldUUIDLeast", "WorldUUIDMost", "Xp"
    );

    private static final String[] SERVER_METADATA_PREFIXES = {
            "Paper.", "Purpur.", "Bukkit.", "Spigot.", "Folia.", "Pufferfish.", "Leaf.", "starlight."
    };

    private static boolean isServerMetadataKey(final String key) {
        for (final var prefix : SERVER_METADATA_PREFIXES) {
            if (key.startsWith(prefix)) return true;
        }
        return false;
    }

    public static boolean isKnownChunkKey(final String key) {
        return CHUNK_KEYS.contains(key) || isServerMetadataKey(key);
    }

    public static boolean isKnownBlockEntityKey(final String key) {
        return BLOCK_ENTITY_KEYS.contains(key) || isServerMetadataKey(key);
    }

    public static boolean isKnownEntityKey(final String key) {
        return ENTITY_KEYS.contains(key) || isServerMetadataKey(key);
    }
}
