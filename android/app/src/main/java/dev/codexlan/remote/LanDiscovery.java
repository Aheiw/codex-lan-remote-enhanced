package dev.codexlan.remote;

import org.json.JSONObject;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Explicit user-initiated UDP discovery. No subnet scanning or credentials in broadcasts. */
final class LanDiscovery {
    static boolean privateIp(String value) {
        if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part:value.split("\\.")) if(Integer.parseInt(part)>255) return false;
        return value.startsWith("10.") || value.startsWith("192.168.") || value.matches("172\\.(1[6-9]|2[0-9]|3[01])\\..*");
    }
    static java.util.List<JSONObject> find() throws Exception {
        String nonce=UUID.randomUUID().toString().replace("-", "");
        byte[] query=new JSONObject().put("type","codex-lan-discover").put("nonce",nonce).toString().getBytes(StandardCharsets.UTF_8);
        Map<String,JSONObject> found=new LinkedHashMap<>();
        try(DatagramSocket socket=new DatagramSocket()) {
            socket.setBroadcast(true); socket.setSoTimeout(400);
            Set<InetAddress> targets=new HashSet<>(); targets.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> interfaces=NetworkInterface.getNetworkInterfaces();
            while(interfaces!=null && interfaces.hasMoreElements()) {
                NetworkInterface network=interfaces.nextElement(); if(!network.isUp() || network.isLoopback())continue;
                for(InterfaceAddress row:network.getInterfaceAddresses()) if(row.getBroadcast()!=null && privateIp(row.getAddress().getHostAddress()))targets.add(row.getBroadcast());
            }
            long end=System.currentTimeMillis()+3500, nextSend=0;
            while(System.currentTimeMillis()<end && !Thread.currentThread().isInterrupted()) {
                if(System.currentTimeMillis()>=nextSend){for(InetAddress target:targets)try{socket.send(new DatagramPacket(query,query.length,target,19443));}catch(Exception ignored){}nextSend=System.currentTimeMillis()+1000;}
                DatagramPacket packet=new DatagramPacket(new byte[2048],2048);
                try{socket.receive(packet);}catch(SocketTimeoutException timeout){continue;}
                try {
                    JSONObject value=new JSONObject(new String(packet.getData(),0,packet.getLength(),StandardCharsets.UTF_8));
                    URI uri=new URI(value.getString("address")); String peer=packet.getAddress().getHostAddress();
                    if(!nonce.equals(value.optString("nonce")) || !"codex-lan-desktop".equals(value.optString("type")) || value.optInt("protocol")!=1 || !privateIp(peer) || !peer.equals(uri.getHost()) || !"https".equals(uri.getScheme()) || uri.getPort()<1024 || !value.optString("fingerprint").matches("[a-f0-9]{64}"))continue;
                    found.put(value.getString("address"),value);
                } catch(Exception ignored){}
            }
        }
        return new ArrayList<>(found.values());
    }
    static RemoteApi candidate(String value) throws Exception {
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
            socket.connect(new InetSocketAddress(uri.getHost(),uri.getPort()<0?443:uri.getPort()),5000);socket.setSoTimeout(5000);socket.startHandshake();
            byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest(socket.getSession().getPeerCertificates()[0].getEncoded());
            StringBuilder fingerprint=new StringBuilder();for(byte b:hash)fingerprint.append(String.format(java.util.Locale.ROOT,"%02x",b&255));
            return new RemoteApi(address,fingerprint.toString(),null);
        }
    }
}
