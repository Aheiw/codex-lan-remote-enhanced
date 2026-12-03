package dev.codexlan.remote;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class NatPierceProfileTest {
    @Test public void changingAccountsCannotReusePhoneIdOrOtherComputerPassword()throws Exception{
        JSONObject old=new JSONObject().put("username","first").put("password","old").put("pcid","phone-id").put("target","computer-id").put("targetPassword","access-secret");
        JSONObject next=NatPierceProfile.credentials(old,"second","new");
        assertEquals("second",next.getString("username"));assertFalse(next.has("pcid"));assertFalse(next.has("target"));assertFalse(next.has("targetPassword"));
        assertEquals("old",old.getString("password"));
    }
    @Test public void returningAccountKeepsSelectedComputerWithoutMutatingLiveUi()throws Exception{
        JSONObject old=new JSONObject().put("username","first").put("password","old").put("pcid","phone-id").put("target","computer-id");
        JSONObject next=NatPierceProfile.credentials(old," first ","new");
        assertEquals("phone-id",next.getString("pcid"));assertEquals("computer-id",next.getString("target"));assertEquals("new",next.getString("password"));assertEquals("old",old.getString("password"));
    }
    @Test public void missingCredentialsDoNotOverwriteSavedAccount()throws Exception{
        JSONObject old=new JSONObject().put("username","first").put("password","old");
        assertThrows(Exception.class,()->NatPierceProfile.credentials(old," ","secret"));
        assertThrows(Exception.class,()->NatPierceProfile.credentials(old,"first",""));
        assertEquals("old",old.getString("password"));
    }
    @Test public void tunnelProbeCannotRestoreDeletedOrReplacedPairing()throws Exception{
        JSONObject before=new JSONObject().put("fingerprint","identity").put("token","auth").put("address","https://10.1.1.1:9443");
        assertTrue(NatPierceProfile.unchanged(before,new JSONObject(before.toString())));
        assertFalse(NatPierceProfile.unchanged(before,null));assertFalse(NatPierceProfile.unchanged(null,before));
        for(String key:new String[]{"fingerprint","token","address"})assertFalse(NatPierceProfile.unchanged(before,new JSONObject(before.toString()).put(key,"changed")));
        assertTrue(NatPierceProfile.unchanged(null,null));
    }
}
