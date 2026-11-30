package dev.codexlan.remote;

import java.io.*;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.*;

/** Small keystore operation wraps a fresh data key; large history never enters keystore IPC. */
final class HistoryEnvelope {
    interface KeyCodec {byte[] apply(byte[] value)throws Exception;}
    private static final byte[] MAGIC={'C','L','H',2};
    private static final int MAX=32*1024*1024;
    static boolean matches(byte[] bytes){return bytes.length>=4&&Arrays.equals(Arrays.copyOf(bytes,4),MAGIC);}
    static byte[] seal(byte[] plain,KeyCodec wrap)throws Exception{
        if(plain.length>MAX)throw new IOException("本地历史超出 32 MB 缓存上限");
        ByteArrayOutputStream compressed=new ByteArrayOutputStream();try(GZIPOutputStream gzip=new GZIPOutputStream(compressed)){gzip.write(plain);}
        byte[] key=new byte[32],iv=new byte[12];SecureRandom random=new SecureRandom();random.nextBytes(key);random.nextBytes(iv);
        try{
            byte[] wrapped=wrap.apply(key);if(wrapped.length>4096)throw new IOException("历史密钥封装无效");
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));cipher.updateAAD(MAGIC);
            byte[] encrypted=cipher.doFinal(compressed.toByteArray());return ByteBuffer.allocate(8+wrapped.length+iv.length+encrypted.length).put(MAGIC).putInt(wrapped.length).put(wrapped).put(iv).put(encrypted).array();
        }finally{Arrays.fill(key,(byte)0);}
    }
    static byte[] open(byte[] envelope,KeyCodec unwrap)throws Exception{
        if(!matches(envelope)||envelope.length<8)throw new IOException("历史缓存格式无效");
        ByteBuffer input=ByteBuffer.wrap(envelope);input.position(4);int length=input.getInt();
        if(length<1||length>4096||input.remaining()<length+28)throw new IOException("历史缓存不完整");
        byte[] wrapped=new byte[length],iv=new byte[12];input.get(wrapped);input.get(iv);byte[] ciphertext=new byte[input.remaining()];input.get(ciphertext);
        byte[] key=unwrap.apply(wrapped);
        try{
            if(key.length!=32)throw new IOException("历史密钥无效");Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));cipher.updateAAD(MAGIC);
            byte[] compressed=cipher.doFinal(ciphertext);ByteArrayOutputStream output=new ByteArrayOutputStream();
            try(GZIPInputStream gzip=new GZIPInputStream(new ByteArrayInputStream(compressed))){byte[] buffer=new byte[32768];int count;while((count=gzip.read(buffer))!=-1){if(output.size()+count>MAX)throw new IOException("本地历史超出缓存上限");output.write(buffer,0,count);}}
            return output.toByteArray();
        }finally{Arrays.fill(key,(byte)0);}
    }
}
