package cloud.timo.TimoCloud.core.managers;

import cloud.timo.TimoCloud.api.events.EventHandler;
import cloud.timo.TimoCloud.api.events.Listener;
import cloud.timo.TimoCloud.api.events.base.BaseConnectEvent;
import cloud.timo.TimoCloud.api.events.base.BaseDisconnectEvent;
import cloud.timo.TimoCloud.api.events.proxy.ProxyRegisterEvent;
import cloud.timo.TimoCloud.api.objects.BaseObject;
import cloud.timo.TimoCloud.common.objects.HttpRequestProperty;
import cloud.timo.TimoCloud.common.utils.ArrayUtil;
import cloud.timo.TimoCloud.common.utils.network.HttpRequestUtil;
import cloud.timo.TimoCloud.core.TimoCloudCore;
import cloud.timo.TimoCloud.core.cloudflare.CloudFlareException;
import cloud.timo.TimoCloud.core.cloudflare.DnsRecord;
import cloud.timo.TimoCloud.core.cloudflare.DnsZone;
import cloud.timo.TimoCloud.core.cloudflare.SrvRecord;
import cloud.timo.TimoCloud.core.objects.Proxy;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.InetAddress;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * Keeps the DNS records for bases (A: &lt;baseId&gt;.base.&lt;domain&gt;) and proxies (SRV: _minecraft._tcp.&lt;hostname&gt;)
 * in CloudFlare up to date.
 * <p>
 * DNS changes are kept to a minimum because resolvers and clients cache records:
 * <ul>
 *     <li>Existing records that already match a base or proxy are adopted instead of being deleted and created again.</li>
 *     <li>Records that are no longer needed (proxy stopped, records from before a core restart) are only deleted after
 *     a grace period. If a proxy comes back on the same port within that time (the base reuses ports), the record stays.</li>
 * </ul>
 */
public class CloudFlareManager implements Listener {

    private static final String CLOUDFLARE_API_URL = "https://api.cloudflare.com/client/v4/";
    private static final long ORPHAN_GRACE_PERIOD_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final long ORPHAN_CHECK_INTERVAL_SECONDS = 30;

    private final ExecutorService executorService;
    private final ScheduledExecutorService scheduler;
    /** Records currently in use by a connected base or registered proxy, by record id */
    private final Set<String> claimedRecordIds = ConcurrentHashMap.newKeySet();
    /** Records managed by TimoCloud that are currently not in use, by record id, with the time they became unused */
    private final Map<String, Orphan> orphans = new ConcurrentHashMap<>();

    public CloudFlareManager() {
        executorService = Executors.newCachedThreadPool();
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(this::deleteExpiredOrphans, ORPHAN_CHECK_INTERVAL_SECONDS, ORPHAN_CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS);
        load();
    }

    public void load() {
        if (!enabled()) return;
        executorService.submit(this::markExistingRecordsAsOrphans);
    }

    @EventHandler
    public void onProxyRegisterEvent(ProxyRegisterEvent event) {
        if (!enabled()) return;
        Proxy proxy = TimoCloudCore.getInstance().getInstanceManager().getProxyByProxyObject(event.getProxy());
        registerProxy(proxy);
    }

    public void registerProxy(Proxy proxy) {
        if (!enabled()) return;
        if (proxy.getDnsRecords() != null && !proxy.getDnsRecords().isEmpty()) return;
        executorService.submit(() -> {
            for (String hostName : getActiveHostnames()) {
                for (String proxyHostName : proxy.getGroup().getHostNames()) {
                    if (!nameMatches(hostName, proxyHostName)) continue;
                    DnsZone zone = getZoneByName(getDomainByHostname(hostName));
                    if (zone == null) {
                        TimoCloudCore.getInstance().severe("No CloudFlare zone found for hostname " + hostName + ".");
                        break;
                    }
                    String srvName = getSRVNameByHostname(hostName);
                    String target = proxy.getBase().getId() + ".base." + zone.getName();
                    DnsRecord record = findSrvRecord(zone, srvName, proxy.getPort(), target);
                    if (record != null) {
                        TimoCloudCore.getInstance().info("Keeping existing DNS record " + srvName + " -> " + target + ":" + proxy.getPort() + " for proxy " + proxy.getName() + ".");
                    } else {
                        record = addRecord(new SrvRecord(null, "SRV", srvName, null, 1, zone, 1, 1, proxy.getPort(), target));
                        if (record != null) {
                            TimoCloudCore.getInstance().info("Created DNS record " + srvName + " -> " + target + ":" + proxy.getPort() + " for proxy " + proxy.getName() + ".");
                        }
                    }
                    if (record != null) {
                        claim(record);
                        proxy.addDnsRecord(record);
                    }
                    break;
                }
            }
        });
    }

    public void unregisterProxy(Proxy proxy) {
        if (!enabled()) return;
        if (proxy.getDnsRecords() == null) return;
        List<DnsRecord> records = new ArrayList<>(proxy.getDnsRecords());
        proxy.getDnsRecords().clear();
        // Do not delete right away: the next proxy usually gets the same port and takes the record over
        records.forEach(this::release);
    }

    @EventHandler
    public void onBaseRegisterEvent(BaseConnectEvent event) {
        if (!enabled()) return;
        BaseObject base = event.getBase();
        executorService.submit(() -> {
            String address = formatInetAddress(base.getIpAddress());
            for (DnsZone zone : getZones()) {
                String name = base.getId() + ".base." + zone.getName();
                DnsRecord existing = getRecords(zone).stream()
                        .filter(record -> record.getType().equals("A") && record.getName().equalsIgnoreCase(name))
                        .findFirst().orElse(null);
                DnsRecord record;
                if (existing == null) {
                    record = addRecord(new DnsRecord(null, "A", name, address, 1, zone));
                    if (record != null) TimoCloudCore.getInstance().info("Created DNS record " + name + " -> " + address + ".");
                } else if (!existing.getContent().equals(address)) {
                    record = updateRecord(existing, new DnsRecord(existing.getId(), "A", name, address, 1, zone));
                    if (record != null) TimoCloudCore.getInstance().info("Updated DNS record " + name + ": " + existing.getContent() + " -> " + address + ".");
                } else {
                    record = existing;
                    TimoCloudCore.getInstance().info("Keeping existing DNS record " + name + " -> " + address + ".");
                }
                if (record != null) claim(record);
            }
        });
    }

    @EventHandler
    public void onBaseUnregisterEvent(BaseDisconnectEvent event) {
        if (!enabled()) return;
        BaseObject base = event.getBase();
        executorService.submit(() -> {
            for (DnsZone zone : getZones()) {
                for (DnsRecord record : getRecords(zone)) {
                    if (record.getName().startsWith(base.getId() + ".base.")) release(record);
                }
            }
        });
    }

    private void claim(DnsRecord record) {
        claimedRecordIds.add(record.getId());
        orphans.remove(record.getId());
    }

    private void release(DnsRecord record) {
        if (record == null || record.getId() == null) return;
        claimedRecordIds.remove(record.getId());
        orphans.putIfAbsent(record.getId(), new Orphan(record, System.currentTimeMillis()));
    }

    /**
     * Records from before this core start are not deleted right away. Bases and proxies adopt them when they connect;
     * whatever is left after the grace period is deleted.
     */
    private void markExistingRecordsAsOrphans() {
        try {
            for (DnsZone zone : getZones()) {
                for (DnsRecord record : getRecords(zone)) {
                    if (record.getName().contains(".base.") && !claimedRecordIds.contains(record.getId())) {
                        orphans.putIfAbsent(record.getId(), new Orphan(record, System.currentTimeMillis()));
                    }
                }
            }
            for (String hostName : getActiveHostnames()) {
                for (DnsRecord record : getMatchingSrvRecords(hostName)) {
                    if (!claimedRecordIds.contains(record.getId())) {
                        orphans.putIfAbsent(record.getId(), new Orphan(record, System.currentTimeMillis()));
                    }
                }
            }
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe(e);
        }
    }

    private void deleteExpiredOrphans() {
        try {
            if (!enabled()) return;
            long now = System.currentTimeMillis();
            for (Map.Entry<String, Orphan> entry : orphans.entrySet()) {
                Orphan orphan = entry.getValue();
                if (claimedRecordIds.contains(entry.getKey())) {
                    orphans.remove(entry.getKey());
                    continue;
                }
                if (now - orphan.since < ORPHAN_GRACE_PERIOD_MILLIS) continue;
                orphans.remove(entry.getKey());
                TimoCloudCore.getInstance().info("Deleting unused DNS record " + orphan.record.getName() + " (" + orphan.record.getContent() + ").");
                deleteRecord(orphan.record);
            }
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe(e);
        }
    }

    private DnsRecord findSrvRecord(DnsZone zone, String name, int port, String target) {
        for (JsonObject json : getRawRecords(zone)) {
            if (!json.get("type").getAsString().equals("SRV")) continue;
            if (!json.get("name").getAsString().equalsIgnoreCase(name)) continue;
            JsonObject data = json.getAsJsonObject("data");
            if (data == null) continue;
            String recordTarget = data.get("target").getAsString();
            if (recordTarget.endsWith(".")) recordTarget = recordTarget.substring(0, recordTarget.length() - 1);
            if (data.get("port").getAsInt() == port && recordTarget.equalsIgnoreCase(target)) {
                return DnsRecord.fromJson(json);
            }
        }
        return null;
    }

    private String getSRVNameByHostname(String hostName) {
        return MessageFormat.format("_minecraft._tcp.{0}", hostName);
    }

    private DnsRecord addRecord(DnsRecord record) {
        try {
            JsonElement result = request(CLOUDFLARE_API_URL + "zones/" + record.getZone().getId() + "/dns_records", "POST", record.toJson().toString());
            return result == null ? null : DnsRecord.fromJson(withZone(result.getAsJsonObject(), record.getZone()));
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe(e);
            return null;
        }
    }

    private DnsRecord updateRecord(DnsRecord existing, DnsRecord record) {
        try {
            JsonElement result = request(CLOUDFLARE_API_URL + "zones/" + existing.getZone().getId() + "/dns_records/" + existing.getId(), "PUT", record.toJson().toString());
            return result == null ? null : DnsRecord.fromJson(withZone(result.getAsJsonObject(), existing.getZone()));
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe(e);
            return null;
        }
    }

    private void deleteRecord(DnsRecord record) {
        try {
            request(CLOUDFLARE_API_URL + "zones/" + record.getZone().getId() + "/dns_records/" + record.getId(), "DELETE");
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe(e);
        }
    }

    private List<String> getActiveHostnames() {
        return (List<String>) TimoCloudCore.getInstance().getFileManager().getCloudFlareConfig().get("hostnames");
    }

    private List<DnsRecord> getMatchingSrvRecords(String hostName) {
        String domain = getDomainByHostname(hostName.trim().toLowerCase());
        DnsZone zone = getZoneByName(domain);
        if (zone == null) return new ArrayList<>();
        return getRecords(zone).stream()
                .filter(record -> record.getType().equals("SRV"))
                .filter(record -> nameMatches(record.getName(), getSRVNameByHostname(hostName)))
                .collect(Collectors.toList());
    }

    private DnsZone getZoneByName(String name) {
        for (DnsZone zone : getZones()) {
            if (zone.getName().equalsIgnoreCase(name)) return zone;
        }
        return null;
    }

    private List<DnsZone> getZones() {
        try {
            JsonElement result = request(CLOUDFLARE_API_URL + "zones?per_page=100", "GET");
            if (result == null) return new ArrayList<>();
            return StreamSupport.stream(result.getAsJsonArray().spliterator(), false)
                    .map(object -> DnsZone.fromJson(object.getAsJsonObject()))
                    .filter(object -> {
                        for (String hostName : getActiveHostnames())
                            if (hostName.toLowerCase().contains(object.getName().trim().toLowerCase()))
                                return true;
                        return false;
                    })
                    .collect(Collectors.toList());
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe("Error while getting DNS zones via API. Check your API access data or internet connection.");
            e.printStackTrace();
            return new ArrayList<>();
        }
    }

    private List<JsonObject> getRawRecords(DnsZone zone) {
        try {
            JsonElement result = request(CLOUDFLARE_API_URL + "zones/" + zone.getId() + "/dns_records?per_page=500", "GET");
            if (result == null) return new ArrayList<>();
            JsonArray jsons = result.getAsJsonArray();
            List<JsonObject> records = new ArrayList<>();
            for (JsonElement json : jsons) {
                records.add(withZone(json.getAsJsonObject(), zone));
            }
            return records;
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe("Error while getting DNS records via API. Check your API access data or internet connection.");
            e.printStackTrace();
            return new ArrayList<>();
        }
    }

    /**
     * The current CloudFlare API no longer returns zone_id/zone_name with a record. Add them from the zone the request was for.
     */
    private static JsonObject withZone(JsonObject record, DnsZone zone) {
        if (!record.has("zone_id") || record.get("zone_id").isJsonNull()) record.addProperty("zone_id", zone.getId());
        if (!record.has("zone_name") || record.get("zone_name").isJsonNull()) record.addProperty("zone_name", zone.getName());
        return record;
    }

    private List<DnsRecord> getRecords(DnsZone zone) {
        return getRawRecords(zone).stream().map(DnsRecord::fromJson).collect(Collectors.toList());
    }

    private boolean enabled() {
        return (Boolean) TimoCloudCore.getInstance().getFileManager().getCloudFlareConfig().get("enabled");
    }

    private JsonElement request(String url, String method, String data, HttpRequestProperty... additionalProperties) throws CloudFlareException {
        try {
            JsonElement response = HttpRequestUtil.requestJson(url, method, data, ArrayUtil.concatArrays(getRequestProperties(), additionalProperties));
            JsonObject jsonObject = response.getAsJsonObject();
            if (!jsonObject.get("success").getAsBoolean()) {
                throw new CloudFlareException("CloudFlare API returned an error: " + jsonObject.get("errors").getAsJsonArray().toString());
            }
            return jsonObject.get("result");
        } catch (Exception e) {
            TimoCloudCore.getInstance().severe("Error while executing request '" + method + " " + url + "': ");
            TimoCloudCore.getInstance().severe(e);
            return null;
        }
    }

    private JsonElement request(String url, String method, HttpRequestProperty... additionalProperties) throws CloudFlareException {
        return request(url, method, (String) null, additionalProperties);
    }

    private static String getDomainByHostname(String hostName) {
        String[] hostNameSplit = hostName.split("\\.");
        return hostNameSplit.length <= 1 ? hostName : hostNameSplit[hostNameSplit.length - 2] + "." + hostNameSplit[hostNameSplit.length - 1];
    }

    private static boolean nameMatches(String a, String b) {
        if (a.equals("*") || b.equals("*")) return true;
        String[] as = a.trim().toLowerCase().split("\\.");
        String[] bs = b.trim().toLowerCase().split("\\.");
        int i = as.length, j = bs.length;
        while (i > 0 && j > 0) {
            i--;
            j--;
            String ac = as[i];
            String bc = bs[j];
            if ((i == 0 && ac.equals("*")) || (j == 0 && bc.equals("*"))) return true;
            if (!ac.equals(bc)) return false;
        }
        return i == j;
    }

    private HttpRequestProperty[] getRequestProperties() {
        return new HttpRequestProperty[]{
                new HttpRequestProperty("X-Auth-Email", (String) TimoCloudCore.getInstance().getFileManager().getCloudFlareConfig().get("email")),
                new HttpRequestProperty("X-Auth-Key", (String) TimoCloudCore.getInstance().getFileManager().getCloudFlareConfig().get("api-key")),
                new HttpRequestProperty("Content-Type", "application/json"),
                new HttpRequestProperty("Accept", "application/json")
        };
    }

    private static String formatInetAddress(InetAddress address) {
        if (address.toString().startsWith("/")) return address.toString().substring(1);
        return address.toString();
    }

    private static class Orphan {
        private final DnsRecord record;
        private final long since;

        private Orphan(DnsRecord record, long since) {
            this.record = record;
            this.since = since;
        }
    }
}
