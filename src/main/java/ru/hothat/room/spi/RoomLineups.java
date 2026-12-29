package ru.hothat.room.spi;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.room.usecase.RoomFounding;
import ru.hothat.team.api.dto.GameMode;

/**
 * Комнаты под готовый состав: реализация {@link RoomLineupPort}.
 *
 * <p>Своих правил здесь нет: сборку комнаты делает {@link RoomFounding}, та
 * же, что у кнопки «Создать игру». Приватность и язык партии заданы
 * заказом: видео-чат собирают по дружбе, а не по дивизиону, и комната из
 * него намеренно межъязыковая — как любая приватная.
 */
@Service
@RequiredArgsConstructor
public class RoomLineups implements RoomLineupPort {

    private final RoomFounding founding;
    @org.springframework.beans.factory.annotation.Autowired private ru.hothat.repository.SaverRoom saver;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public String openPrivateRoom(PrivateRoomOrder order) {
        var room=founding.found(new RoomFounding.Order(
                order.hostUid(), order.name(), order.capacity(), true,
                "sabotage".equals(order.mode()) ? "sabotage" : GameMode.CLASSIC.wireValue(), null, false)).room();
        if(!order.conferenceMembers().isEmpty()){
            var data=new java.util.LinkedHashMap<String,Object>(ru.hothat.util.Json.map(room.getTestBotRuntime()));
            data.put("conferenceMembers",order.conferenceMembers());
            room.setTestBotRuntime(data);
            saver.save(room);
        }
        return room.getId();
    }
}
