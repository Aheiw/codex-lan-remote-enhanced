package dev.codexlan.remote;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/** Small, independently implemented adapter for the official Android tunnel protocol. */
final class NatPierceProtocol {
    static final class Computer {
        private final String id,name;
        Computer(String id,String name){this.id=id;this.name=name;}
        String id(){return id;} String name(){return name;}
    }
    static List<Computer> computers(String value) {
        List<Computer> result = new ArrayList<>();
        String[] parts = (value == null ? "" : value).split("\\|", -1);
        for (int i = 0; i + 1 < parts.length; i += 2) {
            String id = parts[i].trim(), name = parts[i + 1].trim();
            if (!id.isEmpty() && result.stream().noneMatch(row -> row.id.equals(id)))
                result.add(new Computer(id, name.isEmpty() ? id : name));
        }
        return result;
    }
    static byte[] ipv4(String value) {
        if (value == null || !value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))
            throw new IllegalArgumentException("皎月连未返回有效的虚拟 IPv4");
        byte[] result = new byte[4]; String[] parts = value.split("\\.");
        for (int i = 0; i < 4; i++) {
            int n = Integer.parseInt(parts[i]);
            if (n > 255) throw new IllegalArgumentException("虚拟 IPv4 无效");
            result[i] = (byte)n;
        }
        if ((result[0]&255) == 0 || (result[0]&255) == 127 || (result[0]&255) >= 224)
            throw new IllegalArgumentException("虚拟 IPv4 无效");
        return result;
    }
    static final class Cidr {
        final String address;
        final int prefix;
        Cidr(String address, int prefix) { this.address = address; this.prefix = prefix; }
    }
    static Cidr cidr(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        int slash = trimmed.indexOf('/');
        if (slash < 7 || slash >= trimmed.length() - 1) return null;
        String host = trimmed.substring(0, slash);
        int prefix;
        try {
            ipv4(host);
            prefix = Integer.parseInt(trimmed.substring(slash + 1));
        } catch (Exception invalid) {
            return null;
        }
        if (prefix < 8 || prefix > 32) return null;
        return new Cidr(host, prefix);
    }
    static InetSocketAddress endpoint(String value) throws Exception {
        if (value == null) throw new IllegalArgumentException("未获得打洞地址");
        String host; int port; int split = value.lastIndexOf(':');
        if (split < 1) throw new IllegalArgumentException("打洞地址无效");
        host = value.substring(0, split); port = Integer.parseInt(value.substring(split+1));
        if (port < 1 || port > 65535) throw new IllegalArgumentException("打洞端口无效");
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length()-1);
            if (!host.contains(":") || !host.matches("[a-fA-F0-9:.]+")) throw new IllegalArgumentException("打洞地址无效");
        } else ipv4(host);
        return new InetSocketAddress(InetAddress.getByName(host), port);
    }
    static void xor(byte[] bytes, int length, byte[] key) {
        if (key == null || key.length == 0 || length < 0 || length > bytes.length)
            throw new IllegalArgumentException("隧道密钥或报文无效");
        for (int i = 0; i < length; i++) bytes[i] ^= key[i % key.length];
    }
    static byte[] control(boolean connect, String client, String server, byte[] key) {
        byte[] result = connect ? new byte[]{69,1,2,3,4,5,6,7,8,9,0,0,0,0,0,0,0,0,0,0}
            : new byte[]{69,0,9,8,7,6,5,4,3,2,1,0,0,0,0,0,0,0,0,0};
        System.arraycopy(ipv4(client),0,result,12,4); System.arraycopy(ipv4(server),0,result,16,4);
        xor(result, result.length, key); return result;
    }
    static int kind(byte[] packet, int length) {
        if (length == 3 && packet[0]==0 && packet[1]==0 && packet[2]==0) return 0;
        if (length == 3 && packet[0]==1 && packet[1]==1 && packet[2]==1) return 1;
        // Only complete IPv4 packets belong to our IPv4 TUN.
        if (length < 20 || (packet[0]&0xf0)!=0x40) return -1;
        int header = (packet[0]&15)*4, total = ((packet[2]&255)<<8)|(packet[3]&255);
        return header >= 20 && header <= length && total == length ? 2 : -1;
    }
}
