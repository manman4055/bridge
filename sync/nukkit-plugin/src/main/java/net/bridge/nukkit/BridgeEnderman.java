package net.bridge.nukkit;

import cn.nukkit.Player;
import cn.nukkit.entity.mob.EntityMob;
import cn.nukkit.level.format.FullChunk;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.network.protocol.AddEntityPacket;

/**
 * 末影人：Nukkit 0.14.3 没有自带 EntityEnderman，这里补一个最小实现，
 * 让 Java 端同步过来的末影人能实体化成可击杀的真实实体（死亡掉落末地门框架，
 * 由 NukkitBridge.onEntityDeath 追加）。无本地 AI，位置由 Java 端驱动。
 * 0.14 客户端末影人 network id = 38。
 */
public class BridgeEnderman extends EntityMob {
    public static final int NETWORK_ID = 38;

    @Override
    public int getNetworkId() {
        return NETWORK_ID;
    }

    public BridgeEnderman(FullChunk chunk, CompoundTag nbt) {
        super(chunk, nbt);
    }

    @Override
    public void spawnTo(Player player) {
        AddEntityPacket pk = new AddEntityPacket();
        pk.type = this.getNetworkId();
        pk.eid = this.getId();
        pk.x = (float) this.x;
        pk.y = (float) this.y;
        pk.z = (float) this.z;
        pk.speedX = (float) this.motionX;
        pk.speedY = (float) this.motionY;
        pk.speedZ = (float) this.motionZ;
        pk.metadata = this.dataProperties;
        player.dataPacket(pk);
        super.spawnTo(player);
    }
}
