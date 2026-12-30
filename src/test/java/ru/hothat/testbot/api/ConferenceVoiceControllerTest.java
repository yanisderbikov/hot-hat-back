package ru.hothat.testbot.api;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import ru.hothat.conference.usecase.ConferenceAccess;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Set;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ConferenceVoiceControllerTest {
    private final ConferenceAccess access=mock(ConferenceAccess.class);
    private final BogdanVoiceController bogdan=mock(BogdanVoiceController.class);
    private final VoiceModelGateway gateway=mock(VoiceModelGateway.class);
    private final ConferenceVoiceController controller=new ConferenceVoiceController(access,bogdan,gateway);
    private static final String ID="vc-0123456789abcdef",STREAM="0123456789abcdef0123456789abcdef";
    private static final HotHatUser USER=new HotHatUser("ordinary-user","user@example.com","",false,false,false);

    @Test void onlyApprovedProfilesAndOrdinaryMembersCanWarmUp(){
        for(String p:ConferenceVoiceController.PROFILES)controller.warmup(USER,ID,p);
        verify(access,times(5)).requireParticipant(ID,USER.uid());
        verify(bogdan).proxy(eq("/warmup"),any(byte[].class),eq(2048),eq(false),isNull(),eq(0),eq(0));
        for(String p:java.util.Set.of("vini","toretto","dasha","ghost"))verify(gateway).post(eq(p),eq("/warmup"),any(byte[].class),eq(2048),eq(180),isNull(),eq(0),eq(0));
        for(String p:java.util.Set.of("rvc","shirik","potsyk","vitya"))assertThrows(ApiException.class,()->controller.warmup(USER,ID,p));
    }

    @Test void onlyOwnerGetsThreeAdditionalProfiles(){
        HotHatUser owner=new HotHatUser("owner","owner@example.com","",true,true,false);
        assertTrue(owner.owner());
        when(gateway.residentProfiles()).thenReturn(Set.of("vitya","potsyk","shirik","vini"));
        var response=controller.prepare(owner,ID,"bogdan").getBody();
        assertEquals(Set.of("bogdan","vini","toretto","dasha","ghost","vitya","potsyk","shirik"),
            new java.util.HashSet<>((java.util.Collection<String>)response.get("profiles")));
        for(String p:ConferenceVoiceController.OWNER_EXTRAS){
            controller.warmup(owner,ID,p);
            verify(gateway).post(eq(p),eq("/warmup"),any(byte[].class),eq(2048),eq(180),isNull(),eq(0),eq(0));
            assertThrows(ApiException.class,()->controller.warmup(USER,ID,p));
            assertThrows(ApiException.class,()->controller.close(USER,ID,p,STREAM));
        }
    }

    @Test void deniedMemberAndGuestCannotUseVoice(){
        doThrow(ApiException.of("CONFERENCE_INVITE_REQUIRED",403)).when(access).requireParticipant(ID,USER.uid());
        assertThrows(ApiException.class,()->controller.warmup(USER,ID,"bogdan"));
        assertThrows(ApiException.class,()->controller.convert(USER,ID,"vini",STREAM,24000,0,mock(HttpServletRequest.class)));
        assertThrows(ApiException.class,()->controller.warmup(new HotHatUser("guest","","",false,false,true),ID,"ghost"));
        verifyNoInteractions(gateway,bogdan);
    }

    @Test void conferencePreparationIsNonBlockingAndRestrictedToMembers(){
        assertEquals(202,controller.prepare(USER,ID,"bogdan").getStatusCode().value());
        verify(access).requireParticipant(ID,USER.uid());
        verify(bogdan).prepareInBackground();
        verify(gateway).prepareConferenceInBackground();
        verify(gateway).residentProfiles();
        verify(bogdan).isPrepared();
        verify(bogdan).progress();
        for(String profile:ConferenceVoiceController.PROFILES)
            if(!"bogdan".equals(profile))verify(gateway).progress(profile);
        assertThrows(ApiException.class,()->controller.prepare(USER,ID,"vini"));
        assertThrows(ApiException.class,()->controller.prepare(new HotHatUser("guest","","",false,false,true),ID,"bogdan"));
        doThrow(ApiException.of("CONFERENCE_INVITE_REQUIRED",403)).when(access).requireParticipant(ID,USER.uid());
        assertThrows(ApiException.class,()->controller.prepare(USER,ID,"bogdan"));
        verifyNoMoreInteractions(bogdan,gateway);
    }

    @Test void preparationReportsOnlyActualApprovedResidentProfiles(){
        when(gateway.residentProfiles()).thenReturn(Set.of("toretto","vini","shirik"));
        when(bogdan.isPrepared()).thenReturn(true);
        when(gateway.progress("dasha")).thenReturn(75);
        var snapshot=controller.prepare(USER,ID,"bogdan").getBody();
        assertEquals(Set.of("toretto","vini","bogdan"),snapshot.get("ready"));
        assertEquals(java.util.Map.of("toretto",100,"vini",100,"bogdan",100,"dasha",75,"ghost",0),snapshot.get("progress"));
        verify(gateway,never()).progress("shirik");
    }

    @Test void closeUsesOnlyCallersDerivedStream(){
        controller.close(USER,ID,"dasha",STREAM);
        verify(gateway).post(eq("dasha"),eq("/close"),any(byte[].class),eq(2048),eq(15),
            eq(BogdanVoiceController.boundStream(USER.uid(),ID,"dasha:"+STREAM)),eq(0),eq(0));
    }
}
