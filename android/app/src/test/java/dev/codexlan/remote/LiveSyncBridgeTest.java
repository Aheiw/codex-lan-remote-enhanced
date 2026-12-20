package dev.codexlan.remote;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

public class LiveSyncBridgeTest {
    private static final String PIN="a".repeat(64);
    private static final String HOST="127.0.0.1";

    private static RemoteApi route(String pin) throws Exception {
        return new RemoteApi("https://"+HOST+":9443",pin,"test");
    }

    private static Socket connect(LiveSyncBridge bridge) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        while(bridge.listeningPort()<0&&System.nanoTime()<deadline)Thread.sleep(10);
        assertTrue(bridge.listeningPort()>0);
        Socket socket=new Socket(HOST,bridge.listeningPort());
        socket.setSoTimeout(4000);
        return socket;
    }

    private static void assertClosed(Socket socket) throws Exception {
        socket.setSoTimeout(4000);
        try { assertEquals(-1,socket.getInputStream().read()); }
        catch(SocketException reset){ /* A reset is also a closed tunnel. */ }
    }

    @Test public void unavailableBridgeExplainsMissingOrMismatchedBuildWithoutExposingPins() throws Exception {
        RemoteApi api=route(PIN);
        assertNull(LiveSyncBridge.startForSession("",()->api));
        assertTrue(LiveSyncBridge.summary().contains("同步版 APK"));
        String other="b".repeat(64);
        assertNull(LiveSyncBridge.startForSession(other,()->api));
        assertTrue(LiveSyncBridge.summary().contains("电脑证书不匹配"));
        assertFalse(LiveSyncBridge.summary().contains(other));
        assertFalse(LiveSyncBridge.summary().contains(PIN));
        assertTrue(LiveSyncBridge.checkChannel().contains("未启动"));
    }

    @Test public void anonymousCheckReportsDatabaseReachabilityAndRejectsStaleResponses() throws Exception {
        RemoteApi api=route(PIN);
        try(ServerSocket server=new ServerSocket(0,4,InetAddress.getByName(HOST));
            LiveSyncBridge bridge=new LiveSyncBridge(PIN,()->api,0,route->new Socket(HOST,server.getLocalPort()))){
            server.setSoTimeout(4000);
            bridge.start();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(bridge.listeningPort()<0&&System.nanoTime()<deadline)Thread.sleep(10);
            for(int status:new int[]{401,200,502,0}){
                var check=java.util.concurrent.CompletableFuture.supplyAsync(bridge::check);
                try(Socket desktop=server.accept()){
                    desktop.setSoTimeout(4000);
                    var input=new java.io.BufferedReader(new java.io.InputStreamReader(desktop.getInputStream()));
                    assertEquals("HEAD / HTTP/1.1",input.readLine());
                    assertEquals("Host: 127.0.0.1:"+bridge.listeningPort(),input.readLine());
                    assertEquals("Connection: close",input.readLine());
                    assertEquals("",input.readLine());
                    if(status==0)bridge.routeChanged();
                    else desktop.getOutputStream().write(("HTTP/1.1 "+status+" Test\r\n\r\n").getBytes());
                }
                String result=check.get(4,TimeUnit.SECONDS);
                if(status==0)assertTrue(result.contains("线路已切换"));
                else if(status==502)assertTrue(result.contains("无法访问 CouchDB"));
                else{
                    assertTrue(result.contains("数据库可达"));
                    assertTrue(result.contains("未验证笔记同步"));
                }
            }
        }
    }

    @Test public void failedDialKeepsDemandAcrossHandoverButOnlyForOneMinute() throws Exception {
        RemoteApi api=route(PIN);
        AtomicInteger attempts=new AtomicInteger();
        try(LiveSyncBridge bridge=new LiveSyncBridge(PIN,()->api,0,route->{
            attempts.incrementAndGet();
            throw new java.net.ConnectException();
        })){
            bridge.start();
            assertFalse(bridge.recentDemand(System.nanoTime()));
            try(Socket local=connect(bridge)){assertClosed(local);}
            assertEquals(2,attempts.get());
            bridge.routeChanged();
            long now=System.nanoTime();
            assertTrue(bridge.recentDemand(now));
            assertFalse(bridge.recentDemand(now+TimeUnit.SECONDS.toNanos(60)));
            bridge.close();
            assertFalse(bridge.recentDemand(now));
        }
    }

    @Test public void transientDialRetriesBeforeForwardingAndNeverReplaysRequest() throws Exception {
        RemoteApi api=route(PIN);
        AtomicInteger attempts=new AtomicInteger();
        try(ServerSocket server=new ServerSocket(0,4,InetAddress.getByName(HOST));
            LiveSyncBridge bridge=new LiveSyncBridge(PIN,()->api,0,route->{
                if(attempts.incrementAndGet()==1)throw new java.net.NoRouteToHostException();
                return new Socket(HOST,server.getLocalPort());
            })){
            server.setSoTimeout(4000);
            bridge.start();
            try(Socket client=connect(bridge)){
                client.getOutputStream().write(72);
                client.shutdownOutput();
                try(Socket desktop=server.accept()){
                    desktop.setSoTimeout(4000);
                    assertEquals(72,desktop.getInputStream().read());
                    assertEquals(-1,desktop.getInputStream().read());
                }
                assertClosed(client);
                assertEquals(2,attempts.get());
            }
        }
    }

    @Test public void handshakeFailureAndRetiredRouteNeverRedial() throws Exception {
        RemoteApi api=route(PIN);
        for(boolean handover:new boolean[]{false,true}){
            AtomicInteger attempts=new AtomicInteger();
            try(LiveSyncBridge bridge=new LiveSyncBridge(PIN,()->api,0,route->{
                attempts.incrementAndGet();
                if(handover)throw new java.net.ConnectException();
                throw new javax.net.ssl.SSLHandshakeException("invalid certificate");
            })){
                bridge.start();
                try(Socket client=connect(bridge)){
                    if(handover){
                        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                        while(!LiveSyncBridge.summary().contains("正在重试")&&System.nanoTime()<deadline)Thread.sleep(10);
                        assertTrue(LiveSyncBridge.summary().contains("正在重试"));
                        bridge.routeChanged();
                        Thread.sleep(750);
                    }
                    assertClosed(client);
                    assertEquals(1,attempts.get());
                }
            }
        }
    }

    @Test public void finishingRequestDoesNotDiscardTheResponse() throws Exception {
        RemoteApi api=route(PIN);
        try(ServerSocket server=new ServerSocket(0,4,InetAddress.getByName(HOST));
            LiveSyncBridge bridge=new LiveSyncBridge(PIN,()->api,0,route->new Socket(HOST,server.getLocalPort()))){
            server.setSoTimeout(4000);
            bridge.start();
            try(Socket client=connect(bridge);Socket desktop=server.accept()){
                desktop.setSoTimeout(4000);
                client.getOutputStream().write(99);
                client.shutdownOutput();
                assertEquals(99,desktop.getInputStream().read());
                assertEquals(-1,desktop.getInputStream().read());
                desktop.getOutputStream().write(42);
                desktop.shutdownOutput();
                assertEquals(42,client.getInputStream().read());
                assertClosed(client);
            }
        }
    }

    @Test public void handoverFreesSlotsBeforeOldHandshakesReturn() throws Exception {
        RemoteApi api=route(PIN);
        CountDownLatch pending=new CountDownLatch(16),release=new CountDownLatch(1);
        AtomicInteger attempts=new AtomicInteger();
        ArrayList<Socket> old=new ArrayList<>();
        try(ServerSocket server=new ServerSocket(0,32,InetAddress.getByName(HOST));
            LiveSyncBridge bridge=new LiveSyncBridge(PIN,()->api,0,route->{
                if(attempts.incrementAndGet()<=16){
                    pending.countDown();
                    if(!release.await(10,TimeUnit.SECONDS))throw new java.io.IOException();
                }
                return new Socket(HOST,server.getLocalPort());
            })){
            server.setSoTimeout(4000);
            bridge.start();
            for(int i=0;i<16;i++)old.add(connect(bridge));
            assertTrue(pending.await(5,TimeUnit.SECONDS));
            bridge.routeChanged();
            for(Socket client:old)assertClosed(client);
            try(Socket fresh=connect(bridge);Socket upstream=server.accept()){
                upstream.setSoTimeout(4000);
                fresh.getOutputStream().write(71);
                assertEquals(71,upstream.getInputStream().read());
                release.countDown();
                for(int i=0;i<16;i++)try(Socket obsolete=server.accept()){assertClosed(obsolete);}
                upstream.getOutputStream().write(82);
                assertEquals(82,fresh.getInputStream().read());
                bridge.routeChanged();
                assertClosed(fresh);
                assertClosed(upstream);
            }
        }finally{
            release.countDown();
            for(Socket socket:old)socket.close();
        }
    }

    @Test public void offlineAndWrongComputerDoNotForwardThenOriginalRecovers() throws Exception {
        AtomicReference<RemoteApi> selected=new AtomicReference<>();
        AtomicInteger opened=new AtomicInteger();
        try(ServerSocket server=new ServerSocket(0,4,InetAddress.getByName(HOST));
            LiveSyncBridge bridge=new LiveSyncBridge(PIN,selected::get,0,route->{
                opened.incrementAndGet();
                return new Socket(HOST,server.getLocalPort());
            })){
            server.setSoTimeout(4000);
            bridge.start();
            try(Socket offline=connect(bridge)){assertClosed(offline);}
            selected.set(route("b".repeat(64)));
            try(Socket other=connect(bridge)){assertClosed(other);}
            assertEquals(0,opened.get());
            assertFalse(bridge.recentDemand(System.nanoTime()));
            selected.set(route(PIN));
            try(Socket client=connect(bridge);Socket desktop=server.accept()){
                desktop.setSoTimeout(4000);
                client.getOutputStream().write(123);
                assertEquals(123,desktop.getInputStream().read());
                bridge.close();
                assertClosed(client);
                assertClosed(desktop);
                assertEquals(-1,bridge.listeningPort());
            }
        }
    }
}
