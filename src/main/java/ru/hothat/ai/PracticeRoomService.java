package ru.hothat.ai;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.port.WordSubmissionPort;
import ru.hothat.game.store.RoomWordDraws;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.repository.SaverRoom;
import ru.hothat.room.usecase.RoomSeats;
import ru.hothat.profile.spi.PlayerCardPort;
import ru.hothat.auth.spi.AccountPort;
import ru.hothat.util.Ids;
import java.time.Instant;
import ru.hothat.room.usecase.RoomFounding;
import ru.hothat.team.spi.RankedTeamPort;

import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class PracticeRoomService {
    private final RoomFounding founding;
    private final RoomSeats seats;
    private final PlayerCardPort cards;
    private final SaverRoom store;
    private final AccountPort accounts;
    private final AiVoiceSeatService voice;
    private final RoomWordDraws draws;
    private final WordSubmissionPort slips;
    private final RankedTeamPort teams;

    RankedTeamPort.TeamSummary activePair(String uid) {
        return teams.teamOf(uid).filter(t -> "active".equalsIgnoreCase(t.status())
                && t.memberUids().size()==2 && t.memberUids().contains(uid)
                && t.memberUids().stream().distinct().count()==2)
                .orElseThrow(() -> ApiException.of("AI_PRACTICE_PAIR",409));
    }

    // Only assemble here. The host starts through the regular camera, recording
    // and game-start pipeline. No inference or recording for an unclaimed room.
    @Transactional
    public String prepare(HotHatUser host, String partner) {
        return prepare(host,partner,false);
    }

    @Transactional
    public String prepare(HotHatUser host,String partner,boolean classic) {
        String name = "Свои";
        if (partner != null) {
            var pair = activePair(host.uid());
            if (!pair.memberUids().contains(partner) || partner.equals(host.uid()))
                throw ApiException.of("AI_PRACTICE_PAIR",409);
            name = pair.name();
        }
        return assemble(List.of(host.uid()), host, partner, name,classic);
    }

    @Transactional
    public String quick(List<String> guests) {
        if (guests.size()<4 || guests.size()>10 || guests.size()%2!=0 || guests.stream().distinct().count()!=guests.size() || guests.stream()
                .anyMatch(uid -> accounts.account(uid).filter(AccountPort.Account::guest).isEmpty()))
            throw ApiException.of("GUEST_MATCH_EXPIRED",409);
        return assemble(guests, new HotHatUser(guests.get(0),"","",false,false,true), guests.get(1),"Кометы",false);
    }

    private String assemble(List<String> guests, HotHatUser host, String partner, String name,boolean classic) {
        boolean quick = guests.size()>=4;
        var created = founding.found(new RoomFounding.Order(host.uid(),
                quick ? "Быстрая игра" : "Тренировка с ИИ",quick ? guests.size() : 4,true,classic?"classic":"sabotage",null,false));
        Room room = created.room();
        String id = room.getId();
        room.setPracticeKind(quick ? "guest-quick" : host.guest() ? "guest-solo" : "training");
        RoomTeam first = team(room,0,name);
        RoomTeam second = team(room,1,"Искры".equalsIgnoreCase(name) ? "Молнии" : "Искры");
        room.setTeamOrder(new ArrayList<>(List.of(first.getTeamId(),second.getTeamId())));
        var sides=new ArrayList<>(List.of(first,second));
        if (quick) {
            for(String label:List.of("Молнии","Ракеты","Звёзды")){
                if(sides.size()*2>=guests.size()) break;
                RoomTeam extra=team(room,sides.size(),label);
                sides.add(extra);
                room.getTeamOrder().add(extra.getTeamId());
            }
        }
        store.save(room);
        assign(first,created.seat().player(),host.guest()?1:0);
        if (partner!=null) assign(first,seat(room,partner),quick?2:0);
        if (quick) {
            for (int i=2;i<guests.size();i++) assign(sides.get(i/2),seat(room,guests.get(i)),i+1);
        } else {
            if (partner==null) voice.add(host,id,first.getTeamId(),"rublisha");
            voice.add(host,id,second.getTeamId(),"plut");
            voice.add(host,id,second.getTeamId(),"shustrik");
        }
        List<String> words = new ArrayList<>();
        for (int i=0;i<3;i++) words.addAll(draws.suggest(room,host.uid(),List.copyOf(words),List.of()));
        if (slips.write(id,host.uid(),words,false).total()<5)
            throw ApiException.of("NOT_ENOUGH_WORDS",409);
        return id;
    }

    private RoomPlayer seat(Room room,String uid) {
        return seats.seatPlayer(room,uid,cards.card(uid).orElse(null),List.of(),RoomSeats.Origin.self()).player();
    }

    private RoomTeam team(Room room,int index,String name) {
        return store.saveTeam(RoomTeam.builder().roomId(room.getId()).teamId("team-"+Ids.hex(8))
                .order(index).score(0).memberUids(new ArrayList<>()).name(name).createdAt(Instant.now()).build());
    }

    private void assign(RoomTeam team,RoomPlayer player,int guestNo) {
        player.setTeamId(team.getTeamId());
        if (guestNo>0) player.setName("Гость "+guestNo);
        store.savePlayer(player);
        var members = new ArrayList<>(team.getMemberUids());
        members.add(player.getUid());
        team.setMemberUids(members);
        store.saveTeam(team);
    }
}
