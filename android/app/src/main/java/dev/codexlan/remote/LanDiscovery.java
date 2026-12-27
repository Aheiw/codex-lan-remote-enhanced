package dev.codexlan.remote;

import org.json.JSONObject;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Only Codex LAN discovery beacons. Broadcasts never contain pairing data. */
final class LanDiscovery {
    static boolean privateIp(String value) {
        if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part:value.split("\\.")) if(Integer.parseInt(part)>255) return false;
        return value.startsWith("10.") || value.startsWith("192.168.") || value.matches("172\\.(1[6-9]|2[0-9]|3[01])\\..*");
    }
    static boolean validReply(JSONObject value, String nonce, String peer) {
        if (!nonce.equals(value.optString("nonce")) || !"codex-lan-desktop".equals(value.optString("type"))
            || value.optInt("protocol") != 1 || !privateIp(peer) || !value.optString("fingerprint").matches("[a-f0-9]{64}")) return false;
        try {
            URI uri = new URI(value.getString("address"));
            return peer.equals(uri.getHost()) && "https".equals(uri.getScheme()) && uri.getPort() >= 1024
                && uri.getPort() <= 65535 && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                && uri.getRawFragment() == null && uri.getRawPath().isEmpty();
        } catch (Exception invalid) {
            return false;
        }
    }
    static List<JSONObject> find(android.content.Context context) throws Exception {
        List<JSONObject> results=new ArrayList<>();
        listen(context, null, results::add);
        return results;
    }
    static void listen(android.content.Context context, String expectedFingerprint, Consumer<JSONObject> onFound) throws Exception {
        listen(context, expectedFingerprint, onFound, false);
    }

    // The desktop may need a full 4s adapter poll to publish its new DHCP address.
    // Reserve the tail of the 6s recovery budget for the authenticated session check.
    static long searchLimitMs(boolean recovering, boolean found) {
        return recovering && !found ? 5000 : 3500;
    }

    static long nextBroadcastMs(long elapsed, boolean recovering) {
        if (recovering && elapsed >= 3000 && elapsed < 4000) return 4500;
        return elapsed + 1000;
    }

    static void listen(android.content.Context context, String expectedFingerprint, Consumer<JSONObject> onFound,
                       boolean recovering) throws Exception {
        String nonce=UUID.randomUUID().toString().replace("-", "");
        byte[] query=new JSONObject().put("type","codex-lan-discover").put("nonce",nonce).toString().getBytes(StandardCharsets.UTF_8);
        Set<String> found=new HashSet<>();
        try(DatagramSocket socket=new DatagramSocket()) {
            // Prefer the physical network even when an in-app tunnel is still up.
            android.net.ConnectivityManager manager=context.getSystemService(android.net.ConnectivityManager.class);
            for(android.net.Network network:manager.getAllNetworks()) {
                android.net.NetworkCapabilities caps=manager.getNetworkCapabilities(network);
                if(caps==null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN))continue;
                if(caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    try {network.bindSocket(socket);break;} catch(java.io.IOException unavailable) { /* network changed */ }
                }
            }
            socket.setBroadcast(true);
            Set<InetAddress> targets=new HashSet<>(); targets.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> interfaces=NetworkInterface.getNetworkInterfaces();
            while(interfaces!=null && interfaces.hasMoreElements()) {
                NetworkInterface network=interfaces.nextElement(); if(!network.isUp() || network.isLoopback())continue;
                for(InterfaceAddress row:network.getInterfaceAddresses()) if(row.getBroadcast()!=null && privateIp(row.getAddress().getHostAddress()))targets.add(row.getBroadcast());
            }
            DatagramPacket packet=new DatagramPacket(new byte[2048],2048);
            long start=System.nanoTime(), nextSend=0;
            while(!Thread.currentThread().isInterrupted()) {
                long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
                long limit = searchLimitMs(recovering, !found.isEmpty());
                if(elapsed>=limit)break;
                if(elapsed>=nextSend){
                    for(InetAddress target:targets)try{socket.send(new DatagramPacket(query,query.length,target,19443));}catch(Exception ignored){}
                    nextSend=nextBroadcastMs(elapsed, recovering);
                }
                socket.setSoTimeout((int)Math.min(400,Math.min(limit,nextSend)-elapsed));
                packet.setLength(packet.getData().length);
                try{socket.receive(packet);}catch(SocketTimeoutException timeout){continue;}
                try {
                    JSONObject value=new JSONObject(new String(packet.getData(),0,packet.getLength(),StandardCharsets.UTF_8));
                    if(!validReply(value,nonce,packet.getAddress().getHostAddress()))continue;
                    if(expectedFingerprint!=null && !expectedFingerprint.equals(value.optString("fingerprint")))continue;
                    if(found.add(value.getString("address")))onFound.accept(value);
                    if(found.size()>=32)break;
                } catch(Exception ignored){}
            }
        }
    }
    static RemoteApi candidate(String value) throws Exception {
        return candidate(value, 5000);
    }
    static RemoteApi candidate(String value, int timeoutMs) throws Exception {
        String address=MobileState.connectionAddress(value);
        URI uri=new URI(address);
        if(!privateIp(uri.getHost()==null?"":uri.getHost()) || !"https".equals(uri.getScheme()) || uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null || !(uri.getPath().isEmpty()||"/".equals(uri.getPath())))throw new Exception("请输入局域网电脑 IPv4 地址，例如 192.168.1.5:9443");
        // First-use trust is restricted to the user-selected local IP; all later calls pin it.
        javax.net.ssl.SSLContext tls=javax.net.ssl.SSLContext.getInstance("TLS");
        tls.init(null,new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager(){
            public java.security.cert.X509Certificate[] getAcceptedIssuers(){return new java.security.cert.X509Certificate[0];}
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain,String auth)throws java.security.cert.CertificateException{throw new java.security.cert.CertificateException();}
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain,String auth)throws java.security.cert.CertificateException{if(chain==null||chain.length==0)throw new java.security.cert.CertificateException();chain[0].checkValidity();}
        }},new java.security.SecureRandom());
        try(javax.net.ssl.SSLSocket socket=(javax.net.ssl.SSLSocket)tls.getSocketFactory().createSocket()){
            long started = System.nanoTime();
            socket.connect(new InetSocketAddress(uri.getHost(),uri.getPort()<0?443:uri.getPort()),timeoutMs);
            int elapsed = (int)java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            socket.setSoTimeout(Math.max(1, timeoutMs - elapsed));
            socket.startHandshake();
            byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest(socket.getSession().getPeerCertificates()[0].getEncoded());
            return new RemoteApi(address,Digests.hex(hash),null);
        }
    }
}
