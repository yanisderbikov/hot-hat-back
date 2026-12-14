package ru.hothat.game.domain;
import org.junit.jupiter.api.Test;
import ru.hothat.testbot.api.VoiceModelGateway;
import static org.junit.jupiter.api.Assertions.*;
class VoiceModelsRegistryTest {
 @Test void newVoicesShareAmmoAndVityaIsPrivate(){
  for(String p:VoiceModelGateway.PROFILES){
   var w=WeaponRegistry.of(WeaponType.of("voice_"+p));
   assertEquals("voice",w.ammoKey());
   assertEquals(30000,w.durationMs());
   assertEquals(EffectLock.VOICE,w.lock());
   assertEquals("vitya".equals(p),w.ownerOnly());
  }
  assertTrue(WeaponType.find("voice_prokurish").isEmpty());
  assertEquals(4,WeaponRegistry.baseArsenal().get("voice").intValue());
  assertEquals(EffectLock.VIDEO,WeaponRegistry.of(WeaponType.MASK_KIT_ZHIRIK).lock());
 }
}
