package cloud.timo.TimoCloud.core.cloudflare;

import cloud.timo.TimoCloud.common.json.JsonObjectBuilder;
import com.google.gson.JsonObject;

public class SrvRecord extends DnsRecord {

    private int priority;
    private int weight;
    private int port;
    private String target;

    public SrvRecord(String id, String type, String name, String content, int ttl, DnsZone zone, int priority, int weight, int port, String target) {
        super(id, type, name, content, ttl, zone);
        this.priority = priority;
        this.weight = weight;
        this.port = port;
        this.target = target;
    }

    public int getPriority() {
        return priority;
    }

    public int getWeight() {
        return weight;
    }

    public int getPort() {
        return port;
    }

    public String getTarget() {
        return target;
    }

    @Override
    public JsonObject toJson() {
        // Current CloudFlare API: full record name (e.g. _minecraft._tcp.example.com) and only these data fields
        return JsonObjectBuilder.create()
                .set("type", getType())
                .set("name", getName())
                .set("ttl", getTtl())
                .set("data", JsonObjectBuilder.create()
                        .set("priority", getPriority())
                        .set("weight", getWeight())
                        .set("port", getPort())
                        .set("target", getTarget())
                        .toJsonObject())
                .toJsonObject();
    }
}
