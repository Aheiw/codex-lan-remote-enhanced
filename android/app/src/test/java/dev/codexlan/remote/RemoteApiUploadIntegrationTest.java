package dev.codexlan.remote;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class RemoteApiUploadIntegrationTest {
    private record TestServer(SSLServerSocket socket, String pin) implements AutoCloseable {
        static TestServer open(Path root) throws Exception {
            Path keyPath=root.resolve("test.p12");
            createKeyStore(keyPath);
            KeyStore keys=KeyStore.getInstance("PKCS12");
            char[] password="upload-test-password".toCharArray();
            try(InputStream input=Files.newInputStream(keyPath)){keys.load(input,password);}
            KeyManagerFactory manager=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            manager.init(keys,password);
            SSLContext tls=SSLContext.getInstance("TLS");
            tls.init(manager.getKeyManagers(),null,null);
            String pin=hex(MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("upload-test").getEncoded()));
            var socket=(SSLServerSocket)tls.getServerSocketFactory().createServerSocket(0,4,java.net.InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(10000);
            return new TestServer(socket,pin);
        }
        RemoteApi client() throws Exception {return new RemoteApi("https://127.0.0.1:"+socket.getLocalPort(),pin,"test");}
        @Override public void close() throws java.io.IOException {socket.close();}
    }

    private static java.util.Map<String,String> headers(InputStream input) throws Exception {
        var headers=new java.util.TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
        for(String line;!(line=readHttpLine(input)).isEmpty();){
            int cut=line.indexOf(':');
            headers.put(line.substring(0,cut),line.substring(cut+1).trim());
        }
        return headers;
    }
    private static void reply(SSLSocket socket, int code, String result) throws Exception {
        byte[] bytes=result.getBytes(StandardCharsets.UTF_8);
        OutputStream output=socket.getOutputStream();
        output.write(("HTTP/1.1 "+code+" Result\r\nContent-Length: "+bytes.length+
            "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        output.write(bytes);
        output.flush();
    }

    @Test public void recoveredLanRoutesCheckOnlyThePinnedSessionUnlessUnsupported() throws Exception {
        Path root=Files.createTempDirectory("remote-route-");
        var worker=Executors.newSingleThreadExecutor();
        try(var server=TestServer.open(root)) {
            var api=server.client();
            Future<?> requests=worker.submit(()->{
                int[] codes={200,404,200,401};
                String[] results={"{\"authenticated\":true}","{}","{\"threads\":[]}","{}"};
                for(int i=0;i<codes.length;i++)try(SSLSocket s=(SSLSocket)server.socket.accept()) {
                    s.setSoTimeout(5000);
                    InputStream in=s.getInputStream();
                    assertTrue(readHttpLine(in).startsWith("GET /v1/"+(i==2?"threads":"session")+" HTTP/"));
                    assertEquals("Bearer test",headers(in).get("Authorization"));
                    reply(s,codes[i],results[i]);
                }
                return null;
            });
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
            LanRecovery.verify(api,deadline);
            LanRecovery.verify(api,deadline);
            assertEquals(401,assertThrows(RemoteApi.ApiException.class,()->LanRecovery.verify(api,deadline)).status);
            assertThrows(java.net.SocketTimeoutException.class,()->LanRecovery.verify(api,System.nanoTime()));
            requests.get(5,TimeUnit.SECONDS);
        }finally{
            worker.shutdownNow();
            Files.deleteIfExists(root.resolve("test.p12"));
            Files.deleteIfExists(root);
        }
    }

    @Test public void lostCommandsOnlyReadTheirOwnReceiptAndNeverRepeatWrites() throws Exception {
        Path root=Files.createTempDirectory("remote-receipt-");
        var worker=Executors.newSingleThreadExecutor();
        try(var server=TestServer.open(root)) {
            RemoteApi api=server.client();
            var body=new JSONObject().put("op","start").put("text","test").put("threadId","chat+one");
            String key="integration-receipt-";
            Future<?> requests=worker.submit(()->{
                for(int i=0;i<5;i++) {
                    try(SSLSocket s=(SSLSocket)server.socket.accept()) {
                        s.setSoTimeout(5000);
                        InputStream in=s.getInputStream();
                        assertTrue(readHttpLine(in).startsWith("POST /v1/command HTTP/"));
                        var fields=headers(in);
                        assertEquals(key+i,fields.get("Idempotency-Key"));
                        assertEquals(body.toString(),new String(in.readNBytes(Integer.parseInt(fields.get("Content-Length"))),StandardCharsets.UTF_8));
                        if(i==0)s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 30\r\nConnection: close\r\n\r\n{}".getBytes(StandardCharsets.US_ASCII));
                        if(i==4)api.cancel();
                    }
                    if(i==4)break;
                    for(int j=0;j<(i==0?4:1);j++)try(SSLSocket s=(SSLSocket)server.socket.accept()) {
                        s.setSoTimeout(5000);
                        InputStream in=s.getInputStream();
                        assertTrue(readHttpLine(in).startsWith("GET /v1/command/receipt?threadId=chat%2Bone HTTP/"));
                        var fields=headers(in);
                        assertEquals(key+i,fields.get("Idempotency-Key"));
                        assertEquals("Bearer test",fields.get("Authorization"));
                        if(i==0&&j==0)reply(s,200,"{\"state\":\"comple");
                        else if(i==0&&j<3)reply(s,200,j==1?"{\"state\":\"unknown\"}":"{\"state\":\"pending\"}");
                        else if(i==2)reply(s,404,"{}");
                        else if(i==3)reply(s,409,"{\"error\":\"rejected\"}");
                        else reply(s,200,"{\"state\":\"complete\",\"id\":\""+key+"0\",\"result\":{\"ok\":true}}");
                    }
                }
                server.socket.setSoTimeout(350);
                assertThrows(java.net.SocketTimeoutException.class,server.socket::accept);
                return null;
            });
            assertTrue(api.call("POST","/v1/command",body,key+0).getBoolean("ok"));
            assertThrows(java.io.IOException.class,()->api.call("POST","/v1/command",body,key+1));
            assertThrows(java.io.IOException.class,()->api.call("POST","/v1/command",body,key+2));
            var error=assertThrows(RemoteApi.ApiException.class,()->api.call("POST","/v1/command",body,key+3));
            assertEquals(409,error.status);
            assertThrows(java.io.IOException.class,()->api.call("POST","/v1/command",body,key+4));
            requests.get(5,TimeUnit.SECONDS);
        }finally{
            worker.shutdownNow();
            Files.deleteIfExists(root.resolve("test.p12"));
            Files.deleteIfExists(root);
        }
    }

    @Test public void negotiatedUploadRechecksOnlyChangedOffsetsAndFallsBackOnlyOnMissingEndpoint() throws Exception {
        Path root=Files.createTempDirectory("remote-batch-");
        var worker=Executors.newSingleThreadExecutor();
        int block=1048576;
        byte[] original=new byte[2*block+73];
        new java.util.Random(43).nextBytes(original);
        File file=Files.write(root.resolve("input.bin"),original).toFile();
        try(var server=TestServer.open(root)) {
            RemoteApi api=server.client();
            String done="{\"done\":true,\"file\":{\"id\":\"ok\"}}";
            String start="{\"offset\":0,\"batchBytes\":2097152}";
            int[] codes={200,409,200,200,200,409,404,200,403};
            String[] replies={start,"{\"reason\":\"UPLOAD_OFFSET_CHANGED\"}","{\"offset\":1048576,\"batchBytes\":2097152}",done,
                start,"{}","{}",done,"{}"};
            Future<?> requests=worker.submit(()->{
                for(int i=0;i<codes.length;i++)try(SSLSocket s=(SSLSocket)server.socket.accept()){
                    s.setSoTimeout(5000);
                    InputStream in=s.getInputStream();
                    String request=readHttpLine(in);
                    var fields=headers(in);
                    if(i==1||i==3||i==5||i==7){
                        int offset=i==3?block:0;
                        int size=Integer.parseInt(fields.get("Content-Length"));
                        if(i==7){
                            assertTrue(request.startsWith("POST /v1/upload?"));
                            assertNull(fields.get("Upload-Batch"));
                            assertEquals(original.length,size);
                        }else{
                            assertTrue(request.startsWith("POST /v1/upload/chunk?"));
                            assertEquals("1",fields.get("Upload-Batch"));
                            assertEquals(String.valueOf(offset),fields.get("Upload-Offset"));
                            assertEquals(Math.min(2*block,original.length-offset),size);
                        }
                        assertArrayEquals(java.util.Arrays.copyOfRange(original,offset,offset+size),in.readNBytes(size));
                    }else assertTrue(request.startsWith("GET /v1/upload/chunk?"));
                    reply(s,codes[i],replies[i]);
                }
                return null;
            });
            for(int expected:new int[]{200,409,200,403}){
                String id=java.util.UUID.randomUUID().toString();
                java.util.concurrent.Callable<JSONObject> submit=()->api.uploadResumable(file,"chat","input.bin","application/octet-stream",
                    id,"",api.cancellationToken(),(bytes,retries)->assertTrue(bytes>=0 && bytes<=original.length));
                if(expected==200)assertEquals("ok",submit.call().getString("id"));
                else assertEquals(expected,assertThrows(RemoteApi.ApiException.class,submit::call).status);
                assertFalse(api.hasActiveUploads());
            }
            requests.get(5,TimeUnit.SECONDS);
        }finally{
            worker.shutdownNow();
            Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(root.resolve("test.p12"));
            Files.deleteIfExists(root);
        }
    }

    @Test public void mismatchedDownloadEndNeverAppendsToPartialFile() throws Exception {
        Path root=Files.createTempDirectory("remote-range-");
        Path file=Files.write(root.resolve("download.part"),"abc".getBytes(StandardCharsets.US_ASCII));
        Path tag=Files.write(root.resolve("download.part.etag"),"\"tag\"".getBytes(StandardCharsets.US_ASCII));
        var worker=Executors.newSingleThreadExecutor();
        try(var server=TestServer.open(root)) {
            Future<?> request=worker.submit(()->{
                try(SSLSocket socket=(SSLSocket)server.socket.accept()) {
                    socket.setSoTimeout(5000);
                    InputStream in=socket.getInputStream();
                    assertTrue(readHttpLine(in).startsWith("GET /v1/file?"));
                    assertEquals("bytes=3-",headers(in).get("Range"));
                    socket.getOutputStream().write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 3-5/9\r\n"+
                        "ETag: \"tag\"\r\nContent-Length: 3\r\nConnection: close\r\n\r\ndef").getBytes(StandardCharsets.US_ASCII));
                }
                return null;
            });
            assertThrows(java.io.IOException.class,()->server.client().downloadTo(file.toFile(),"chat","sample"));
            request.get(5,TimeUnit.SECONDS);
            assertArrayEquals("abc".getBytes(StandardCharsets.US_ASCII),Files.readAllBytes(file));
            assertFalse(Files.exists(tag));
        } finally {
            worker.shutdownNow();
            Files.deleteIfExists(file);
            Files.deleteIfExists(tag);
            Files.deleteIfExists(root.resolve("test.p12"));
            Files.deleteIfExists(root);
        }
    }

    @Test public void invalidFirstFrameDoesNotPreventResumingAndReadingTwoFramesOnOneConnection() throws Exception {
        Path root=Files.createTempDirectory("remote-state-");
        ExecutorService worker=Executors.newSingleThreadExecutor();
        Path keyPath=root.resolve("test.p12");
        try(var fixture=TestServer.open(root)) {
                SSLServerSocket server=fixture.socket;
                RemoteApi api=fixture.client();
                Future<?> request=worker.submit(()->{
                    for (int attempt=0;attempt<2;attempt++) try(SSLSocket socket=(SSLSocket)server.accept()){
                        socket.setSoTimeout(5000);
                        InputStream input=socket.getInputStream();
                        assertTrue(readHttpLine(input).startsWith("GET /v1/state?delta=1&timelineReplies=1&stream=1&replyPrefixes=2&replyAppend=1&after=0 HTTP/"));
                        while(!readHttpLine(input).isEmpty()){}
                        var output=new java.io.DataOutputStream(socket.getOutputStream());
                        output.writeBytes("HTTP/1.1 200 OK\r\nContent-Type: application/x-codex-state-v1\r\nConnection: close\r\n\r\n");
                        if (attempt == 0) {
                            output.writeInt(0);
                            output.flush();
                            continue;
                        }
                        for(int v=0;v<2;v++){
                            var bytes=new ByteArrayOutputStream();
                            try(var gzip=new java.util.zip.GZIPOutputStream(bytes)){
                                gzip.write(new JSONObject().put("sync","delta").put("baseVersion",v).put("version",v+1)
                                    .toString().getBytes(StandardCharsets.UTF_8));
                            }
                            output.writeInt(bytes.size());
                            output.write(bytes.toByteArray());
                        }
                        output.flush();
                    }
                    return null;
                });
                try {
                    assertThrows(java.io.IOException.class, () -> api.readState("0",true));
                    assertFalse(api.streaming());
                    assertEquals(1,api.readState("0",true).getInt("version"));
                    assertTrue(api.streaming());
                    assertEquals(2,api.readState("1",false).getInt("version"));
                }finally{api.cancel();}
                request.get(5,TimeUnit.SECONDS);
        }finally{
            worker.shutdownNow();
            Files.deleteIfExists(keyPath);
            Files.deleteIfExists(root);
        }
    }

    @Test public void cancellingUnusedPairingReleasesOnlyTheNewSessionOverPinnedTls() throws Exception {
        Path root=Files.createTempDirectory("remote-pairing-");
        try(var fixture=TestServer.open(root)) {
                SSLServerSocket server=fixture.socket;
                String pin=fixture.pin;
                String address="https://127.0.0.1:"+server.getLocalPort();
                RemoteApi candidate=new RemoteApi(address,pin,null);
                RemoteApi saved=new RemoteApi(address,pin,null);
                try(var issued=PairingHandshake.Pending.issued(saved,new JSONObject().put("token","saved"))){
                    issued.saved();
                }
                JSONObject result=new JSONObject().put("token","unused");
                assertThrows(IllegalStateException.class,()->PairingHandshake.Pending.issued(saved,result));
                assertEquals("saved",saved.token);
                assertThrows(Exception.class,()->PairingHandshake.Pending.issued(candidate,new JSONObject().put("token",JSONObject.NULL)));
                assertNull(candidate.token);
                var pending=PairingHandshake.Pending.issued(candidate,result);
                candidate.cancel();
                candidate.token="replacement";
                pending.close();
                pending.close();
                server.setSoTimeout(5000);
                try(SSLSocket socket=(SSLSocket)server.accept()){
                    socket.setSoTimeout(5000);
                    InputStream input=socket.getInputStream();
                    assertTrue(readHttpLine(input).startsWith("DELETE /v1/session HTTP/"));
                    String auth=null;
                    for(String line;!(line=readHttpLine(input)).isEmpty();){
                        if(line.regionMatches(true,0,"Authorization:",0,14))auth=line.substring(14).trim();
                    }
                    assertEquals("Bearer unused",auth);
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
                        .getBytes(StandardCharsets.US_ASCII));
                }
                server.setSoTimeout(400);
                assertThrows(java.net.SocketTimeoutException.class,server::accept);
        }finally{
            try(var files=Files.walk(root)){for(Path file:files.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.deleteIfExists(file);}
        }
    }

    @Test public void uploadDiagnosticsMeasureOnlyNewBytesAcrossStatusChecks() throws Exception {
        Path root=Files.createTempDirectory("remote-upload-metrics-");
        ExecutorService worker=Executors.newSingleThreadExecutor();
        var storeField=Diagnostics.class.getDeclaredField("store");
        storeField.setAccessible(true);
        Object previous=storeField.get(null);
        DiagnosticLogStore log=new DiagnosticLogStore(root.resolve("diagnostics.log").toFile());
        try(var fixture=TestServer.open(root)) {
            File source=Files.write(root.resolve("source.bin"),new byte[4096]).toFile();
                SSLServerSocket server=fixture.socket;
                String done="{\"done\":true,\"file\":{\"id\":\"ok\"}}";
                String[] replies={done,"{\"offset\":0}",null,"{\"offset\":1024}",null,done,
                    "{\"offset\":1024}",done,"{\"offset\":4096}",done};
                int[] postOffsets={-1,-1,0,-1,1024,-1,-1,1024,-1,-1};
                Future<?> requests=worker.submit(()->{
                    for(int i=0;i<replies.length;i++)try(SSLSocket socket=(SSLSocket)server.accept()){
                        socket.setSoTimeout(10000);
                        InputStream input=socket.getInputStream();
                        String request=readHttpLine(input);
                        var headers=headers(input);
                        if(postOffsets[i]<0)assertTrue(request.startsWith("GET "));
                        else{
                            assertTrue(request.startsWith("POST "));
                            assertEquals(String.valueOf(postOffsets[i]),headers.get("Upload-Offset"));
                            assertEquals(4096-postOffsets[i],input.readNBytes(Integer.parseInt(headers.get("Content-Length"))).length);
                        }
                        reply(socket,replies[i]==null?503:200,replies[i]==null?"{}":replies[i]);
                    }
                    return null;
                });
                RemoteApi api=fixture.client();
                storeField.set(null,log);
                int[] expectedCounts={0,1,2,2};
                for(int i=0;i<expectedCounts.length;i++){
                    long start=System.nanoTime();
                    JSONObject receipt=api.uploadResumable(source,"chat","file.bin","application/octet-stream",
                        "integration-metrics-"+i,"",api.cancellationToken(),(bytes,retries)->{});
                    long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
                    assertEquals("ok",receipt.getString("id"));
                    var samples=log.recentEvents().stream().filter(line->line.contains(" UPLOAD ")).toList();
                    assertEquals(expectedCounts[i],samples.size());
                    if(i==1){
                        String sample=samples.get(0);
                        assertTrue(sample,sample.contains("bytes=4096 ")&&sample.contains("retries=2 resumed=false"));
                        long duration=Long.parseLong(sample.split("duration_ms=")[1].split(" ")[0]);
                        assertTrue(sample,duration>=1400&&duration<=elapsed);
                        assertTrue(sample,sample.contains("bytes_per_second="+4096000/duration+" "));
                    }
                    if(i==2)assertTrue(samples.get(1).matches("(?s).*bytes=3072 .*retries=0 resumed=true.*"));
                }
                requests.get(5,TimeUnit.SECONDS);
        }finally{
            worker.shutdownNow();
            var writer=Diagnostics.class.getDeclaredField("WRITER");
            writer.setAccessible(true);
            try{((ExecutorService)writer.get(null)).submit(()->{}).get(5,TimeUnit.SECONDS);}
            finally{storeField.set(null,previous);}
            try(var files=Files.walk(root)){for(Path file:files.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.deleteIfExists(file);}
        }
    }

    @Test public void resumeAfterRetryWithParallelChunksAndRangeDownload() throws Exception {
        Path root=Files.createTempDirectory("remote-transfer-");
        ExecutorService workers=Executors.newFixedThreadPool(3);
        SSLServerSocket server=null;
        try {
            Path keyPath=root.resolve("test.p12");
            createKeyStore(keyPath);
            KeyStore keys=KeyStore.getInstance("PKCS12");
            char[] password="upload-test-password".toCharArray();
            try(InputStream input=Files.newInputStream(keyPath)){keys.load(input,password);}
            KeyManagerFactory manager=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            manager.init(keys,password);
            SSLContext tls=SSLContext.getInstance("TLS");
            tls.init(manager.getKeyManagers(),null,null);
            server=(SSLServerSocket)tls.getServerSocketFactory().createServerSocket(0,4,java.net.InetAddress.getByName("127.0.0.1"));
            SSLServerSocket listener=server;
            int chunk=1048576;
            byte[] original=new byte[3*chunk+91];
            new java.util.Random(37).nextBytes(original);
            byte[] received=new byte[original.length];
            System.arraycopy(original,0,received,0,chunk);
            var failed=new java.util.concurrent.atomic.AtomicBoolean();
            var offsets=java.util.concurrent.ConcurrentHashMap.<Integer>newKeySet();
            var lastChunk=new java.util.concurrent.CountDownLatch(1);
            Future<?> requests=workers.submit(()->{
                for(int index=0;index<7;index++){
                    SSLSocket client=(SSLSocket)listener.accept();
                    workers.submit(()->{
                try(client){
                    client.setSoTimeout(10000);
                    InputStream input=client.getInputStream();
                    OutputStream output=client.getOutputStream();
                    String request=readHttpLine(input);
                    var headers=new java.util.TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
                    for(String line;!(line=readHttpLine(input)).isEmpty();){
                        int cut=line.indexOf(':');headers.put(line.substring(0,cut),line.substring(cut+1).trim());
                    }
                    if(request.startsWith("GET /v1/file?")){
                        assertEquals("bytes=50-",headers.get("Range"));
                        assertEquals("\"part\"",headers.get("If-Range"));
                        output.write(("HTTP/1.1 206 Partial Content\r\nETag: \"part\"\r\nContent-Range: bytes 50-"+
                            (original.length-1)+"/"+original.length+"\r\nContent-Length: "+(original.length-50)+
                            "\r\nConnection: close\r\n\r\n").getBytes());
                        output.write(original,50,original.length-50);
                        output.flush();return null;
                    }
                    String reply="{\"offset\":"+chunk+"}";
                    int code=200;
                    if(request.startsWith("POST ")){
                        int offset=Integer.parseInt(headers.get("Upload-Offset"));
                        byte[] bytes=input.readNBytes(Integer.parseInt(headers.get("Content-Length")));
                        if(!failed.getAndSet(true)){code=503;reply="{\"error\":\"busy\"}";}
                        else{
                            offsets.add(offset);
                            System.arraycopy(bytes,0,received,offset,bytes.length);
                            if(offset==3*chunk)lastChunk.countDown();
                            if(offset==2*chunk){
                                try{lastChunk.await(3,TimeUnit.SECONDS);}catch(InterruptedException e){throw new java.io.IOException(e);}
                                reply="{\"done\":true,\"file\":{\"id\":\"done\"}}";
                            }else reply="{\"offset\":"+(2*chunk)+"}";
                        }
                    }
                    byte[] bytes=reply.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    output.write(("HTTP/1.1 "+code+" Result\r\nContent-Type: application/json\r\nContent-Length: "+
                        bytes.length+"\r\nConnection: close\r\n\r\n").getBytes());
                    output.write(bytes);output.flush();
                }
                return null;
                    });
                }
                return null;
            });
            String pin=hex(MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("upload-test").getEncoded()));
            RemoteApi api=new RemoteApi("https://127.0.0.1:"+server.getLocalPort(),pin,"test");
            Path source=Files.write(root.resolve("source.bin"),original);
            var retryCount=new java.util.concurrent.atomic.AtomicInteger();
            JSONObject receipt=api.uploadResumable(source.toFile(),"chat","file.bin","application/octet-stream",
                "integration-file-001","",api.cancellationToken(),(bytes,retries)->retryCount.set(retries));
            assertEquals("done",receipt.getString("id"));
            assertEquals(1,retryCount.get());
            assertFalse(offsets.contains(0));
            assertArrayEquals(original,received);
            assertFalse(api.hasActiveUploads());
            Path target=Files.write(root.resolve("download.part"),java.util.Arrays.copyOf(original,50));
            Files.write(root.resolve("download.part.etag"),"\"part\"".getBytes());
            api.downloadTo(target.toFile(),"chat","file");
            requests.get(5,TimeUnit.SECONDS);
            assertArrayEquals(original,Files.readAllBytes(target));
            assertFalse(Files.exists(root.resolve("download.part.etag")));
        }finally{
            if(server!=null)server.close();workers.shutdownNow();
            try(var files=Files.walk(root)){for(Path file:files.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.deleteIfExists(file);}
        }
    }
    @Test public void uploadSendsOriginalBytesOverPinnedTlsAndReadsDesktopReceipt() throws Exception {
        Path root = Files.createTempDirectory("remote-api-upload-test-");
        ExecutorService serverWorker = Executors.newSingleThreadExecutor();
        SSLServerSocket server = null;
        Future<?> serverTask = null;
        try {
            Path keyStorePath = root.resolve("server.p12");
            createKeyStore(keyStorePath);
            char[] password = "upload-test-password".toCharArray();
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream input = Files.newInputStream(keyStorePath)) {
                keyStore.load(input, password);
            }
            X509Certificate certificate = (X509Certificate) keyStore.getCertificate("upload-test");
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, password);
            SSLContext serverTls = SSLContext.getInstance("TLS");
            serverTls.init(keys.getKeyManagers(), null, null);

            AtomicReference<byte[]> received = new AtomicReference<>();
            AtomicReference<String> authorization = new AtomicReference<>();
            AtomicReference<String> idempotencyKey = new AtomicReference<>();
            AtomicReference<String> contentLength = new AtomicReference<>();
            server = (SSLServerSocket) serverTls.getServerSocketFactory().createServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(10000);
            SSLServerSocket listening = server;
            serverTask = serverWorker.submit(() -> {
                try (SSLSocket socket = (SSLSocket) listening.accept()) {
                    socket.setSoTimeout(10000);
                    socket.startHandshake();
                    InputStream input = socket.getInputStream();
                    String requestLine = readHttpLine(input);
                    assertTrue(requestLine.startsWith("POST /v1/upload?"));
                    java.util.Map<String, String> headers = new java.util.HashMap<>();
                    for (String line; !(line = readHttpLine(input)).isEmpty();) {
                        int separator = line.indexOf(':');
                        if (separator > 0) headers.put(line.substring(0, separator).trim().toLowerCase(java.util.Locale.ROOT),
                            line.substring(separator + 1).trim());
                    }
                    authorization.set(headers.get("authorization"));
                    idempotencyKey.set(headers.get("idempotency-key"));
                    contentLength.set(headers.get("content-length"));
                    int expectedLength = Integer.parseInt(contentLength.get());
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream(expectedLength);
                    byte[] buffer = new byte[65536];
                    int remaining = expectedLength;
                    while (remaining > 0) {
                        int count = input.read(buffer, 0, Math.min(buffer.length, remaining));
                        if (count < 0) throw new java.io.EOFException("upload body ended early");
                        bytes.write(buffer, 0, count);
                        remaining -= count;
                    }
                    received.set(bytes.toByteArray());
                    byte[] response = new JSONObject().put("file",
                        new JSONObject().put("id", "server-file-id").put("size", bytes.size()))
                        .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    OutputStream output = socket.getOutputStream();
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                        + response.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    output.write(response);
                    output.flush();
                } catch (Throwable error) {
                    throw new java.util.concurrent.CompletionException(error);
                }
            });

            byte[] original = new byte[2_308_328];
            for (int i = 0; i < original.length; i++) original[i] = (byte) (i * 31 + (i >>> 8));
            File source = root.resolve("source.bin").toFile();
            Files.write(source.toPath(), original);
            String fingerprint = hex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
            String address = "https://127.0.0.1:" + server.getLocalPort();
            String operationId = "integration-upload-operation-001";
            RemoteApi api = new RemoteApi(address, fingerprint, "integration-test-token");

            JSONObject receipt = api.upload(source, "thread-id", source.getName(),
                "application/octet-stream", operationId, bytes -> {});
            serverTask.get(15, TimeUnit.SECONDS);

            assertEquals("server-file-id", receipt.getString("id"));
            assertEquals(original.length, receipt.getLong("size"));
            assertArrayEquals(original, received.get());
            assertEquals("Bearer integration-test-token", authorization.get());
            assertEquals(operationId, idempotencyKey.get());
            assertEquals(String.valueOf(original.length), contentLength.get());
            assertFalse(api.hasActiveUploads());
        } finally {
            if (server != null) server.close();
            if (serverTask != null && !serverTask.isDone()) serverTask.cancel(true);
            serverWorker.shutdownNow();
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); }
                    catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
                });
            }
        }
    }

    @Test public void uploadPreservesCapacityDiagnosticsFromPinnedTls429Response() throws Exception {
        Path root = Files.createTempDirectory("remote-api-upload-429-test-");
        ExecutorService serverWorker = Executors.newSingleThreadExecutor();
        SSLServerSocket server = null;
        Future<?> serverTask = null;
        try {
            Path keyStorePath = root.resolve("server.p12");
            createKeyStore(keyStorePath);
            char[] password = "upload-test-password".toCharArray();
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream input = Files.newInputStream(keyStorePath)) {
                keyStore.load(input, password);
            }
            X509Certificate certificate = (X509Certificate) keyStore.getCertificate("upload-test");
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, password);
            SSLContext serverTls = SSLContext.getInstance("TLS");
            serverTls.init(keys.getKeyManagers(), null, null);

            server = (SSLServerSocket) serverTls.getServerSocketFactory().createServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(10000);
            SSLServerSocket listening = server;
            serverTask = serverWorker.submit(() -> {
                try (SSLSocket socket = (SSLSocket) listening.accept()) {
                    socket.setSoTimeout(10000);
                    socket.startHandshake();
                    InputStream input = socket.getInputStream();
                    assertTrue(readHttpLine(input).startsWith("POST /v1/upload?"));
                    java.util.Map<String, String> headers = new java.util.HashMap<>();
                    for (String line; !(line = readHttpLine(input)).isEmpty();) {
                        int separator = line.indexOf(':');
                        if (separator > 0) headers.put(line.substring(0, separator).trim().toLowerCase(java.util.Locale.ROOT),
                            line.substring(separator + 1).trim());
                    }
                    int expectedLength = Integer.parseInt(headers.get("content-length"));
                    assertEquals(expectedLength, input.readNBytes(expectedLength).length);

                    JSONObject body = new JSONObject()
                        .put("error", "电脑上传通道已满，请稍后重试")
                        .put("reason", "UPLOAD_CAPACITY")
                        .put("activeUploads", new org.json.JSONArray()
                            .put(new JSONObject().put("idleMs", 8200).put("receivedBytes", 1700)
                                .put("name", "private.png").put("id", "private-upload-id"))
                            .put(new JSONObject().put("idleMs", 300).put("receivedBytes", 64)));
                    byte[] response = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    OutputStream output = socket.getOutputStream();
                    output.write(("HTTP/1.1 429 Too Many Requests\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                        + response.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    output.write(response);
                    output.flush();
                } catch (Throwable error) {
                    throw new java.util.concurrent.CompletionException(error);
                }
            });

            byte[] original = "original image bytes without transformation".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            File source = root.resolve("source.png").toFile();
            Files.write(source.toPath(), original);
            String fingerprint = hex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
            RemoteApi api = new RemoteApi("https://127.0.0.1:" + server.getLocalPort(),
                fingerprint, "integration-test-token");

            RemoteApi.UploadException rejection = assertThrows(RemoteApi.UploadException.class,
                () -> api.upload(source, "thread-id", source.getName(), "image/png",
                    "integration-upload-capacity-001", bytes -> {}));
            serverTask.get(15, TimeUnit.SECONDS);

            assertEquals(429, rejection.status);
            assertTrue(rejection.getMessage().contains("电脑上传通道已满"));
            assertTrue(rejection.getMessage().contains("原因码：HTTP_429"));
            assertTrue(rejection.getMessage().contains("失败阶段：校验回执"));
            assertTrue(rejection.getMessage().contains("未结束 2 条"));
            assertTrue(rejection.getMessage().contains("最久空闲 8 秒"));
            assertTrue(rejection.getMessage().contains("单条最多已收 1700 字节"));
            assertFalse(rejection.getMessage().contains("private.png"));
            assertFalse(rejection.getMessage().contains("private-upload-id"));
            assertFalse(rejection.getMessage().contains("integration-test-token"));
            assertFalse(api.hasActiveUploads());
        } finally {
            if (server != null) server.close();
            if (serverTask != null && !serverTask.isDone()) serverTask.cancel(true);
            serverWorker.shutdownNow();
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); }
                    catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
                });
            }
        }
    }

    private static String readHttpLine(InputStream input) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (;;) {
            int value = input.read();
            if (value < 0) throw new java.io.EOFException("HTTP headers ended early");
            if (value == '\r') {
                if (input.read() != '\n') throw new java.io.IOException("invalid HTTP line ending");
                return bytes.toString("US-ASCII");
            }
            bytes.write(value);
            if (bytes.size() > 8192) throw new java.io.IOException("HTTP header line too long");
        }
    }

    private static void createKeyStore(Path destination) throws Exception {
        String executable = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
            ? "keytool.exe" : "keytool";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", executable);
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "upload-test",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost",
            "-ext", "SAN=ip:127.0.0.1", "-storetype", "PKCS12", "-keystore", destination.toString(),
            "-storepass", "upload-test-password", "-keypass", "upload-test-password", "-noprompt")
            .redirectErrorStream(true).start();
        String output;
        try (InputStream input = process.getInputStream()) {
            output = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertTrue("keytool timed out", process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(output, 0, process.exitValue());
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format(java.util.Locale.ROOT, "%02x", item & 255));
        return value.toString();
    }
}
