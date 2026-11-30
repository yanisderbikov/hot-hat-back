package ru.hothat.testbot.usecase;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Method;
import static org.junit.jupiter.api.Assertions.*;
class NeuroSongFiveContractTest {
 @Test void exactSceneAndFiveSecondReference() throws Exception {
  Method scene=NeuroReplacementPilotService.class.getDeclaredMethod("songScene");scene.setAccessible(true);
  NeuroScenePlan plan=(NeuroScenePlan)scene.invoke(null);
  assertEquals(10,plan.durationSeconds());
  assertEquals("я могууууу почесать яйцо, пока течет мой любимый кетчуп ... мяу",plan.spokenText());
  assertTrue(plan.speechStyle().contains("Sing"));
  Method length=NeuroReplacementPilotService.class.getDeclaredMethod("validSongReferenceDuration",double.class);length.setAccessible(true);
  assertEquals(true,length.invoke(null,5.0));assertEquals(false,length.invoke(null,7.5));assertEquals(false,length.invoke(null,9.75));
 }
}
