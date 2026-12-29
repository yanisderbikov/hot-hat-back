package ru.hothat.ai;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.port.WordSubmissionPort;
import ru.hothat.game.store.RoomWordDraws;
import ru.hothat.room.api.dto.CreateRoomTeamRequestDTO;
import ru.hothat.room.api.dto.EnterRoomRequestDTO;
import ru.hothat.room.usecase.CreateRoomTeamUseCase;
import ru.hothat.room.usecase.EnterRoomUseCase;
import ru.hothat.room.usecase.JoinRoomTeamUseCase;
import ru.hothat.room.usecase.RoomFounding;
import ru.hothat.team.spi.RankedTeamPort;

import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class PracticeRoomService {
    private final RoomFounding founding;
    private final CreateRoomTeamUseCase create;
    private final JoinRoomTeamUseCase join;
    private final EnterRoomUseCase enter;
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
        String name = "Свои";
        if (partner != null) {
            var pair = activePair(host.uid());
            if (!pair.memberUids().contains(partner) || partner.equals(host.uid()))
                throw ApiException.of("AI_PRACTICE_PAIR",409);
            name = pair.name();
        }
        var room = founding.found(new RoomFounding.Order(host.uid(), "Тренировка с ИИ",
                4, true, "classic", null, false)).room();
        String id = room.getId();
        String first = create.run(host,id,new CreateRoomTeamRequestDTO(name)).team().teamId();
        String other = "Искры".equalsIgnoreCase(name) ? "Молнии" : "Искры";
        String second = create.run(host,id,new CreateRoomTeamRequestDTO(other)).team().teamId();
        join.run(host,id,first);
        if (partner == null) {
            voice.add(host,id,first,"rublisha");
        } else {
            // The other member opted in themselves. Never forward elevated roles.
            var teammate = new HotHatUser(partner,"","",false,false,false);
            enter.run(teammate,id,new EnterRoomRequestDTO(false,null));
            join.run(teammate,id,first);
        }
        voice.add(host,id,second,"plut");
        voice.add(host,id,second,"shustrik");
        List<String> words = new ArrayList<>();
        for (int i=0;i<3;i++) words.addAll(draws.suggest(room,host.uid(),List.copyOf(words),List.of()));
        if (slips.write(id,host.uid(),words,false).total()<5)
            throw ApiException.of("NOT_ENOUGH_WORDS",409);
        return id;
    }
}
