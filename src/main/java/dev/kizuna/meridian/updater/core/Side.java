package dev.kizuna.meridian.updater.core;

/** 模组装在哪端：两端、仅客户端、仅专用服务器。 */
public enum Side {
    BOTH("both"), CLIENT("client"), SERVER("server");

    private final String key;

    Side(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    public static Side of(String key) {
        for (Side side : values()) {
            if (side.key.equals(key)) {
                return side;
            }
        }
        throw new IllegalArgumentException("不认识的端 " + key);
    }

    /** 这台机器（客户端或专用服务器）该不该装这一项。 */
    public boolean appliesTo(boolean client) {
        return this == BOTH || (client ? this == CLIENT : this == SERVER);
    }
}
