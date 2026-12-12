package cn.hycer.mirror.tab;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * 跨服 Tab 同步消息包。
 */
public class TabSyncMessage {

    @JsonProperty("type")
    private String type; // "UPDATE" or "OFFLINE"

    @JsonProperty("players")
    private List<TabPlayerEntry> players = new ArrayList<>();

    public TabSyncMessage() {}

    public TabSyncMessage(String type, List<TabPlayerEntry> players) {
        this.type = type;
        this.players = players != null ? players : new ArrayList<>();
    }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public List<TabPlayerEntry> getPlayers() { return players; }
    public void setPlayers(List<TabPlayerEntry> players) { this.players = players; }
}
