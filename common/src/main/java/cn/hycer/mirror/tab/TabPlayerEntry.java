package cn.hycer.mirror.tab;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Objects;
import java.util.UUID;

/**
 * 跨服 Tab 同步的玩家信息数据载体。
 */
public class TabPlayerEntry {

    @JsonProperty("uuid")
    private UUID uuid;

    @JsonProperty("name")
    private String name;

    @JsonProperty("skinValue")
    private String skinValue;

    @JsonProperty("skinSignature")
    private String skinSignature;

    @JsonProperty("latency")
    private int latency;

    public TabPlayerEntry() {}

    public TabPlayerEntry(UUID uuid, String name, String skinValue, String skinSignature, int latency) {
        this.uuid = uuid;
        this.name = name;
        this.skinValue = skinValue;
        this.skinSignature = skinSignature;
        this.latency = latency;
    }

    public UUID getUuid() { return uuid; }
    public void setUuid(UUID uuid) { this.uuid = uuid; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getSkinValue() { return skinValue; }
    public void setSkinValue(String skinValue) { this.skinValue = skinValue; }

    public String getSkinSignature() { return skinSignature; }
    public void setSkinSignature(String skinSignature) { this.skinSignature = skinSignature; }

    public int getLatency() { return latency; }
    public void setLatency(int latency) { this.latency = latency; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TabPlayerEntry that)) return false;
        return latency == that.latency
                && Objects.equals(uuid, that.uuid)
                && Objects.equals(name, that.name)
                && Objects.equals(skinValue, that.skinValue)
                && Objects.equals(skinSignature, that.skinSignature);
    }

    @Override
    public int hashCode() {
        return Objects.hash(uuid, name, skinValue, skinSignature, latency);
    }
}
