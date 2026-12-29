package ru.hothat.ai;

import org.junit.jupiter.api.Test;
import ru.hothat.config.ApiException;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class AiVoiceSeatPolicyTest {
    private Room room(boolean ranked, boolean test){
        return Room.builder().id("hat-1234567890abcdef").ranked(ranked)
                .isTestRoom(test).phase("setup").build();
    }
    private RoomPlayer player(String id,String team,boolean scripted){
        return RoomPlayer.builder().roomId("hat-1234567890abcdef").uid(id).teamId(team)
                .isTestBot(scripted).build();
    }
    @Test void acceptsSingleRealHumanInClassicAndSabotage(){
        for(String mode:List.of("classic","sabotage")){
            Room r=room(false,false);r.setGameMode(mode);
            assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"team-a",
                    List.of(player("human-1","team-a",false))));
        }
    }
    @Test void standardTestRoomsCanPairVoiceAIWithExistingScriptedTeammates(){
        Room r=room(false,true);
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"team-a",
                List.of(player("human-1","team-a",false),player("testbot-abcdef-1","team-a",true))));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"team-a",
                List.of(player("testbot-abcdef-1","team-a",true))));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"team-a",
                List.of(player("testbot-abcdef-1","team-a",true),
                        player("testbot-abcdef-2","team-a",true))));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(room(false,false),"team-a",
                List.of(player("testbot-abcdef-1","team-a",true))));
    }
    @Test void rejectsRankedAndFullRealPair(){
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(room(true,false),"team-a",
                List.of(player("human-1","team-a",false))));
        Room managed=room(false,false);
        managed.setManagedMatchmaking(true);
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(managed,"team-a",List.of(),true));
    }
    @Test void oneDuoPerOrdinaryRoomWithHostAndOwnerPolicies(){
        Room r=room(false,false);
        var players=List.of(player("ai-gpt-live-1","A",true),player("ai-gpt-live-2","A",true),
                player("ai-gpt-live-3","B",true),player("human","C",false));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"A",List.of()));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"A",players.subList(0,1)));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(r,"B",players));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"B",players,true));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"C",players));
        var teams=List.of(List.of("ai-gpt-live-1","ai-gpt-live-2"),List.of("ai-gpt-live-3","ai-gpt-live-4"));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.checkRosters(teams,false));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.checkRosters(teams,true));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(room(false,false),"team-a",
                List.of(player("human-1","team-a",false),player("human-2","team-a",false))));
    }
    @Test void ownerCanStageExactlyTwoAiTeammates() {
        Room r=room(false,true);
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(
                r,"team-a",List.of(),true));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(
                r,"team-a",List.of(player("ai-gpt-live-aaaaaaaaaaaaaaaaaa","team-a",true)),true));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(
                r,"team-a",List.of(
                    player("ai-gpt-live-aaaaaaaaaaaaaaaaaa","team-a",true),
                    player("ai-gpt-live-bbbbbbbbbbbbbbbbbb","team-a",true)),true));
    }
    @Test void ownerCanReplaceLastScriptedPartnerWithSecondVoiceAi(){
        Room r=room(false,true);
        List<RoomPlayer> members=List.of(
                player("ai-gpt-live-aaaaaaaaaaaaaaaaaa","team-a",true),
                player("testbot-abcdef-1","team-a",true));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(r,"team-a",members,true));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(r,"team-a",members,false));
    }
    @Test void roomHostAndAdminCannotStageAiOnlyPair() {
        Room r=room(false,true);
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(
                r,"team-a",List.of(),false));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(
                r,"team-a",List.of(player("ai-gpt-live-aaaaaaaaaaaaaaaaaa","team-a",true)),false));
        assertDoesNotThrow(()->AiVoiceSeatPolicy.requireEligible(
                r,"team-b",List.of(
                    player("human-1","team-b",false),
                    player("ai-gpt-live-aaaaaaaaaaaaaaaaaa","team-a",true)),false));
    }
    @Test void noMoreThanFiveAiSeatsPerRoom() {
        Room r=room(false,true);
        List<RoomPlayer> roster=java.util.stream.IntStream.range(0,5)
                .mapToObj(i->player("ai-gpt-live-"+String.format("%018d",i),"team-"+i,true))
                .toList();
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(r,"team-next",roster,true));
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(r,"team-next",roster,false));
    }
    @Test void refusesMidGame(){
        Room r=room(false,false);r.setPhase("active");
        assertThrows(ApiException.class,()->AiVoiceSeatPolicy.requireEligible(r,"team-a",
                List.of(player("human-1","team-a",false))));
    }
}
