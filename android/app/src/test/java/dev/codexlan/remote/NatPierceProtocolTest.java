package dev.codexlan.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public class NatPierceProtocolTest {
    @Test public void listPairsKeepNamesAndDropTrailingEmptyAndDuplicates(){
        var rows=NatPierceProtocol.computers("12345678|工作电脑|abc|笔记本|12345678|重复|");
        assertEquals(2,rows.size());assertEquals("12345678",rows.get(0).id());assertEquals("笔记本",rows.get(1).name());
        assertTrue(NatPierceProtocol.computers(null).isEmpty());
    }
    @Test public void controlsMatchWireBytesAndXorDoesNotDriftAcrossPackets(){
        byte[] key={11,22,33};
        byte[] hello=NatPierceProtocol.control(true,"10.1.2.3","10.1.2.1",key);
        NatPierceProtocol.xor(hello,hello.length,key);
        assertArrayEquals(new byte[]{69,1,2,3,4,5,6,7,8,9,0,0,10,1,2,3,10,1,2,1},hello);
        byte[] bye=NatPierceProtocol.control(false,"10.1.2.3","10.1.2.1",key);
        NatPierceProtocol.xor(bye,bye.length,key);
        assertArrayEquals(new byte[]{69,0,9,8,7,6,5,4,3,2,1,0,10,1,2,3,10,1,2,1},bye);
    }
    @Test public void recognizesHeartbeatAndRemoteDisconnectWithoutWritingTun(){
        assertEquals(0,NatPierceProtocol.kind(new byte[]{0,0,0},3));
        assertEquals(1,NatPierceProtocol.kind(new byte[]{1,1,1},3));
        assertEquals(-1,NatPierceProtocol.kind(new byte[]{1,0,1},3));
    }
    @Test public void onlyCompleteIpv4PacketsEnterTun(){
        byte[] packet=new byte[24];packet[0]=0x45;packet[3]=24;
        assertEquals(2,NatPierceProtocol.kind(packet,24));
        assertEquals(-1,NatPierceProtocol.kind(packet,23));
        packet[0]=0x4f;assertEquals(-1,NatPierceProtocol.kind(packet,24));
        packet[0]=0x60;assertEquals(-1,NatPierceProtocol.kind(packet,24));
    }
    @Test public void numericEndpointsSupportIpv4AndBracketedIpv6()throws Exception{
        assertEquals(1234,NatPierceProtocol.endpoint("192.0.2.10:1234").getPort());
        assertEquals(2345,NatPierceProtocol.endpoint("[2001:db8::1]:2345").getPort());
    }
    @Test public void malformedEndpointsCannotTriggerDnsLookups(){
        for(String value:new String[]{"example.com:1234","10.1.1.1:0","10.1.1.1:65536","10.1.999.1:44","[example.com]:44","10.1.1.1"}){
            assertThrows(Exception.class,()->NatPierceProtocol.endpoint(value));
        }
    }
    @Test public void rejectsInvalidKeysAndVirtualAddresses(){
        assertThrows(IllegalArgumentException.class,()->NatPierceProtocol.xor(new byte[1],1,new byte[0]));
        assertThrows(IllegalArgumentException.class,()->NatPierceProtocol.xor(new byte[1],2,new byte[]{1}));
        for(String value:new String[]{"",null,"127.0.0.1","0.1.2.3","224.0.0.1","10.256.0.1","10.1.1.1/24","host"})
            assertThrows(IllegalArgumentException.class,()->NatPierceProtocol.ipv4(value));
    }
}
