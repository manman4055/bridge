package net.bridge.nukkit;

import cn.nukkit.level.ChunkManager;
import cn.nukkit.level.generator.Generator;
import cn.nukkit.math.NukkitRandom;
import cn.nukkit.math.Vector3;

import java.util.HashMap;
import java.util.Map;

/**
 * 下界世界的"虚空"生成器。
 * 下界地形由 Java 端（世界权威）按需同步覆盖，本地只提供空区块承接。
 */
public class BridgeVoidGen extends Generator {

    private ChunkManager cm;
    private final Map<String, Object> settings = new HashMap<>();

    public BridgeVoidGen() {}

    public BridgeVoidGen(Map<String, Object> settings) {
        if (settings != null) this.settings.putAll(settings);
    }

    @Override
    public int getId() {
        return TYPE_INFINITE;
    }

    @Override
    public void init(ChunkManager cm, NukkitRandom rand) {
        this.cm = cm;
    }

    @Override
    public void generateChunk(int cx, int cz) {
        // 纯虚空：地形全部来自 Java 端区块同步
    }

    @Override
    public void populateChunk(int cx, int cz) {
    }

    @Override
    public Map<String, Object> getSettings() {
        return settings;
    }

    @Override
    public String getName() {
        return "bridgevoid";
    }

    @Override
    public Vector3 getSpawn() {
        return new Vector3(8, 48, 8);
    }

    @Override
    public ChunkManager getChunkManager() {
        return cm;
    }
}
