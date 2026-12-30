package dev.codexlan.remote;

import java.net.URI;
import org.json.JSONObject;

/** Configuration and narrow virtual-subnet routing, independent of Android UI. */
public final class EasyTierProfile {
    public static final String INSTANCE = "codex-lan-android";
    static final String PUBLIC_PEER = "tcp://dreamlife.indevs.in:11010";
    static final String BACKUP_PEER = "tcp://us01.225284.xyz:11010";
    static String updatedPeers(String saved) {
        String value = saved.trim();
        if (value.isEmpty() || value.equals("tcp://public.easytier.cn:11010")
                || value.equals("tcp://public.easytier.top:11010")) return PUBLIC_PEER + "\n" + BACKUP_PEER;
        return value.equals(PUBLIC_PEER)?value+"\n"+BACKUP_PEER:value;
    }
    public final String name, secret, address, subnet, peers;
    public final int prefix;
    public final boolean dhcp, kcpProxy;
    public EasyTierProfile(String name, String secret, String cidr, String peers) throws Exception {
        this(name, secret, cidr, peers, false);
    }
    // In DHCP mode cidr describes the expected network, never a requested phone IP.
    public EasyTierProfile(String name, String secret, String cidr, String peers, boolean dhcp) throws Exception {
        this(name, secret, cidr, peers, dhcp, true);
    }
    public EasyTierProfile(String name, String secret, String cidr, String peers, boolean dhcp, boolean kcpProxy) throws Exception {
        this.dhcp = dhcp;
        this.kcpProxy = kcpProxy;
        this.name = name.trim(); this.secret = secret; this.peers = peers.trim();
        if (this.name.isEmpty() || this.name.length() > 128 || secret.length() > 512) throw new Exception("网络名称不能为空，且名称/密钥长度不能过长");
        String[] parts = cidr.trim().split("/", -1);
        if (parts.length != 2 || !parts[1].matches("[0-9]{1,2}")) throw new Exception("请填写手机虚拟 IPv4/前缀，例如 10.90.0.2/24");
        prefix = Integer.parseInt(parts[1]);
        if (prefix < 8 || prefix > 30) throw new Exception("预览版支持 /8 至 /30 的虚拟子网");
        address = parts[0]; long ip = ipv4(address);
        long mask = (0xffffffffL << (32 - prefix)) & 0xffffffffL;
        long network = ip & mask;
        if (ip == network || ip == (network | (~mask & 0xffffffffL)) || ip >>> 24 == 0 || ip >>> 24 == 127 || ip >>> 24 >= 224) throw new Exception("请输入可分配给手机的虚拟主机地址");
        subnet = ((network >>> 24) & 255) + "." + ((network >>> 16) & 255) + "." + ((network >>> 8) & 255) + "." + (network & 255);
        if (this.peers.isEmpty()) throw new Exception("请至少填写一个可达的组网节点地址");
        String[] entries = this.peers.split("\\r?\\n");
        if (entries.length > 16) throw new Exception("最多支持 16 个节点地址");
        for (String value : entries) {
            if (value.trim().isEmpty()) continue;
            URI peer = new URI(value.trim());
            if (!java.util.Arrays.asList("tcp", "udp", "ws", "wss", "quic", "wg").contains(peer.getScheme()) || peer.getHost() == null || peer.getRawUserInfo() != null) throw new Exception("节点格式应为 tcp://主机:端口 或其他 EasyTier 协议地址");
            // Routing transport packets back into their own TUN would create a loop.
            if (peer.getHost().matches("[0-9.]+") && (ipv4(peer.getHost()) & mask) == network) throw new Exception("组网节点应填底层网络地址，不能填本虚拟子网内的地址");
        }
    }
    boolean containsComputer(String target) throws Exception {
        String host = new URI(MobileState.connectionAddress(target)).getHost();
        long mask = (0xffffffffL << (32 - prefix)) & 0xffffffffL;
        long ip = ipv4(host);
        return (dhcp || !address.equals(host)) && (ip & mask) == ipv4(subnet)
            && ip != ipv4(subnet) && ip != (ipv4(subnet) | (~mask & 0xffffffffL));
    }
    private static long integer(Object value, String field) throws Exception {
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            long result = ((Number) value).longValue();
            if (Double.isFinite(number) && number == result) return result;
        } else if (value instanceof String && ((String) value).trim().matches("[0-9]+")) {
            try { return Long.parseLong(((String) value).trim()); } catch (NumberFormatException ignored) {}
        }
        throw new Exception("虚拟地址字段 " + field + " 格式无效");
    }
    private static String address(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            long ip = integer(object.opt("addr"), "addr");
            if (ip < 0 || ip > 0xffffffffL) throw new Exception("虚拟地址字段 addr 超出范围");
            return ((ip >>> 24)&255)+"."+((ip >>> 16)&255)+"."+((ip >>> 8)&255)+"."+(ip&255);
        }
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (text.contains("/")) text = text.substring(0, text.indexOf('/'));
            ipv4(text);
            return text;
        }
        throw new Exception("虚拟地址字段 address 格式无效");
    }
    private static long ipv4(String value) throws Exception {
        String[] octets = value.split("\\.", -1); if (octets.length != 4) throw new Exception("IPv4 地址格式不正确");
        long ip = 0;
        for (String octet : octets) {
            if (!octet.matches("0|[1-9][0-9]{0,2}")) throw new Exception("IPv4 地址格式不正确");
            int number = Integer.parseInt(octet); if (number > 255) throw new Exception("IPv4 地址超出范围"); ip = (ip << 8) | number;
        }
        return ip;
    }
    private static String quote(String value) {
        StringBuilder result = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '\\' || c == '"') result.append('\\').append(c);
            else if (c < 32 || c == 127) result.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else result.append(c);
        }
        return result.append('"').toString();
    }
    public String toml() {
        StringBuilder config = new StringBuilder("instance_name = ").append(quote(INSTANCE))
            .append("\nhostname = \"codex-lan-android\"\ndhcp = ").append(dhcp);
        if (!dhcp) config.append("\nipv4 = ").append(quote(address + "/" + prefix));
        config.append("\nlisteners = []\nrpc_portal = \"127.0.0.1:0\"\n[network_identity]\nnetwork_name = ").append(quote(name))
            .append("\nnetwork_secret = ").append(quote(secret)).append('\n');
        for (String peer : peers.split("\\r?\\n")) if (!peer.trim().isEmpty()) config.append("\n[[peer]]\nuri = ").append(quote(peer.trim())).append('\n');
        return config.append("\n[flags]\nenable_encryption = true\nenable_ipv6 = false\nenable_kcp_proxy = ")
            .append(kcpProxy).append('\n').toString();
    }
    public EasyTierProfile assigned(JSONObject value) throws Exception {
        return assigned(value, dhcp ? address : null, 0);
    }
    // Before the first TUN, EasyTier can report its fallback network while
    // routes are still missing peer IPv4s. Let native DHCP check again.
    EasyTierProfile assigned(JSONObject value, String computerHost, long waitRemainingMs) throws Exception {
        String host = address(value.opt("address"));
        long bits = integer(value.opt("network_length"), "network_length");
        if (bits < 8 || bits > 30) throw new Exception("虚拟地址字段 network_length 超出范围");
        EasyTierProfile assigned = new EasyTierProfile(name,secret,host+"/"+bits,peers,false,kcpProxy);
        boolean wrongSubnet = assigned.prefix != prefix || !assigned.subnet.equals(subnet);
        boolean conflict = host.equals(computerHost);
        if (dhcp && waitRemainingMs > 0 && (wrongSubnet || conflict)) return null;
        if (wrongSubnet) {
            throw new Exception("分配地址 " + assigned.address + "/" + assigned.prefix
                + " 不在配置子网 " + subnet + "/" + prefix + " 内，请检查电脑是否在线及两端组网配置");
        }
        if (conflict) throw new Exception("分配地址与电脑虚拟地址重复，请检查电脑和组网节点");
        return assigned;
    }
}
