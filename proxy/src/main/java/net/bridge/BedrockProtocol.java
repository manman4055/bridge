package net.bridge;

/**
 * Bedrock (MCPE 0.14.3) 包 ID 常量表。
 *
 * 权威来源：从 Nukkit-0.14.3.jar 的 cn.nukkit.network.protocol.ProtocolInfo 反编译提取。
 * 注意：0.14.3 的包 ID 使用【有符号 byte】，负数表示 客户端→服务端 方向。
 */
public final class BedrockProtocol {
    public static final int CURRENT_PROTOCOL = 70;

    public static final int LOGIN_PACKET = -113;
    public static final int PLAY_STATUS_PACKET = -112;
    public static final int DISCONNECT_PACKET = -111;
    public static final int BATCH_PACKET = -110;
    public static final int TEXT_PACKET = -109;
    public static final int SET_TIME_PACKET = -108;
    public static final int START_GAME_PACKET = -107;
    public static final int ADD_PLAYER_PACKET = -106;
    public static final int REMOVE_PLAYER_PACKET = -105;
    public static final int ADD_ENTITY_PACKET = -104;
    public static final int REMOVE_ENTITY_PACKET = -103;
    public static final int ADD_ITEM_ENTITY_PACKET = -102;
    public static final int TAKE_ITEM_ENTITY_PACKET = -101;
    public static final int MOVE_ENTITY_PACKET = -100;
    public static final int MOVE_PLAYER_PACKET = -99;
    public static final int REMOVE_BLOCK_PACKET = -98;
    public static final int UPDATE_BLOCK_PACKET = -97;
    public static final int ADD_PAINTING_PACKET = -96;
    public static final int EXPLODE_PACKET = -95;
    public static final int LEVEL_EVENT_PACKET = -94;
    public static final int BLOCK_EVENT_PACKET = -93;
    public static final int ENTITY_EVENT_PACKET = -92;
    public static final int MOB_EFFECT_PACKET = -91;
    public static final int UPDATE_ATTRIBUTES_PACKET = -90;
    public static final int MOB_EQUIPMENT_PACKET = -89;
    public static final int MOB_ARMOR_EQUIPMENT_PACKET = -88;
    public static final int INTERACT_PACKET = -87;
    public static final int USE_ITEM_PACKET = -86;
    public static final int PLAYER_ACTION_PACKET = -85;
    public static final int HURT_ARMOR_PACKET = -84;
    public static final int SET_ENTITY_DATA_PACKET = -83;
    public static final int SET_ENTITY_MOTION_PACKET = -82;
    public static final int SET_ENTITY_LINK_PACKET = -81;
    public static final int SET_HEALTH_PACKET = -80;
    public static final int SET_SPAWN_POSITION_PACKET = -79;
    public static final int ANIMATE_PACKET = -78;
    public static final int RESPAWN_PACKET = -77;
    public static final int DROP_ITEM_PACKET = -76;
    public static final int CONTAINER_OPEN_PACKET = -75;
    public static final int CONTAINER_CLOSE_PACKET = -74;
    public static final int CONTAINER_SET_SLOT_PACKET = -73;
    public static final int CONTAINER_SET_DATA_PACKET = -72;
    public static final int CONTAINER_SET_CONTENT_PACKET = -71;
    public static final int CRAFTING_DATA_PACKET = -70;
    public static final int CRAFTING_EVENT_PACKET = -69;
    public static final int ADVENTURE_SETTINGS_PACKET = -68;
    public static final int BLOCK_ENTITY_DATA_PACKET = -67;
    public static final int PLAYER_INPUT_PACKET = -66;
    public static final int FULL_CHUNK_DATA_PACKET = -65;
    public static final int SET_DIFFICULTY_PACKET = -64;
    public static final int CHANGE_DIMENSION_PACKET = -63;
    public static final int SET_PLAYER_GAMETYPE_PACKET = -62;
    public static final int PLAYER_LIST_PACKET = -61;
    public static final int TELEMETRY_EVENT_PACKET = -60;
    public static final int SPAWN_EXPERIENCE_ORB_PACKET = -59;
    public static final int CLIENTBOUND_MAP_ITEM_DATA_PACKET = -58;
    public static final int MAP_INFO_REQUEST_PACKET = -57;
    public static final int REQUEST_CHUNK_RADIUS_PACKET = -56;
    public static final int CHUNK_RADIUS_UPDATE_PACKET = -55;
    public static final int ITEM_FRAME_DROP_ITEM_PACKET = -54;
    public static final int REPLACE_SELECTED_ITEM_PACKET = -53;

    private BedrockProtocol() {}

    /** 包 ID 是否为 客户端→服务端 方向（负数） */
    public static boolean toServer(int id) { return id < 0; }

    /** 取对端方向的包 ID（0.14.3 中同一包在两个方向使用相反符号） */
    public static int mirror(int id) { return -id; }
}
