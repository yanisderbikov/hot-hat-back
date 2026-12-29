package ru.hothat.room.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.chat.spi.ChatCommandPort;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.model.social.RoomInvite;
import ru.hothat.profile.spi.PlayerCardPort;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.GetterSocial;
import ru.hothat.repository.SaverSocial;
import ru.hothat.room.api.dto.AcceptedRoomInviteResponseDTO;
import ru.hothat.room.api.dto.RoomInviteState;
import ru.hothat.room.domain.RoomAccessPolicy;
import ru.hothat.room.domain.RoomPhase;
import ru.hothat.room.domain.RoomPresence;
import ru.hothat.sabotage.spi.SabotageArmoryPort;
import ru.hothat.util.Divisions;

import java.time.Instant;
import java.util.List;

/**
 * Принять приглашение и сесть в комнату.
 *
 * <p>Принятие и вход — одно действие, а не два. Раньше их было два: движок
 * заводил место, а браузер следом читал комнату и решал, пускать ли себя
 * ({@code app-core.js:4818}). Между ними умещался старт партии, и человек
 * оказывался с местом в комнате, куда его уже не впустят.
 *
 * <p>Допуск здесь тот же, что у входа по идентификатору: приглашение отвечает
 * на вопрос «звали ли меня», а не «можно ли мне сюда». Раньше эти вопросы
 * различались: приглашённый садился мимо проверки дивизиона и упирался в отказ
 * только при выдаче видеотокена — то есть сидел в комнате без видео и без
 * объяснения.
 *
 * <p>Право адресата — инвариант сценария: чужое приглашение и несуществующее
 * отвечают по-разному только потому, что первое требует чтения самой строки.
 */
@Service
@RequiredArgsConstructor
public class AcceptRoomInviteUseCase {

    private final RoomAccessGuard roomAuthz;
    private final GetterRoom getterRoom;
    private final GetterSocial getterSocial;
    private final SaverSocial saverSocial;
    /** Обойма мемов принадлежит области диверсий, а не оболочке учётки. */
    private final SabotageArmoryPort armory;
    /** Имя, аватар и дивизион — у карточки игрока, а не в оболочке учётки. */
    private final PlayerCardPort cards;
    /** Значок входящих принадлежит переписке; комната только просит его погасить. */
    private final ChatCommandPort chat;
    private final RoomInvites roomInvites;
    private final RoomSeats roomSeats;
    private final RoomProjections projections;
    private final EnterRoomUseCase enterRoom;

    @PreAuthorize("hasRole('USER')")
    @Transactional
    public AcceptedRoomInviteResponseDTO run(HotHatUser user, String inviteId) {
        RoomInvite invite = getterSocial.getRoomInvite(inviteId)
                .orElseThrow(() -> ApiException.of("ROOM_INVITE_NOT_FOUND", 404));
        if (!user.uid().equals(invite.getToUid())) {
            throw ApiException.of("ROOM_INVITE_FORBIDDEN", 403);
        }

        Room room = roomAuthz.requireRoomForWrite(invite.getRoomId());
        long now = System.currentTimeMillis();
        RoomInviteState state = roomInvites.stateOf(user.uid(), invite, room, now);
        if (!state.available()) {
            throw refusal(state);
        }

        if (Boolean.TRUE.equals(room.getIsTestRoom())) {
            // Reuse the test-room reservation transaction including the released bot's loadout.
            String bot = null;
            if (invite.getTargetTeamId() != null) {
                var team = getterRoom.getTeam(room.getId(), invite.getTargetTeamId()).orElse(null);
                if (team != null && team.getMemberUids() != null) {
                    var ids = team.getMemberUids();
                    var reserved = ru.hothat.util.Json.map(ru.hothat.util.Json.map(room.getTestBotRuntime())
                            .get(ru.hothat.testbot.usecase.ReleaseTestBotSeatUseCase.RESERVED_SLOTS));
                    int index = invite.getSeatIndex() == null ? 0 : invite.getSeatIndex();
                    if (index < ids.size() && reserved.containsKey(ids.get(index))) bot = ids.get(index);
                    else bot = ids.stream().filter(reserved::containsKey).findFirst().orElse(null);
                }
            }
            var entered = enterRoom.run(user, room.getId(), new ru.hothat.room.api.dto.EnterRoomRequestDTO(true, bot));
            accept(invite, user.uid());
            return new AcceptedRoomInviteResponseDTO(roomInvites.describe(user.uid(), invite, room,
                    armory.loadout(user.uid()).size(), now), entered.room(), entered.seat());
        }

        List<String> loadout = armory.requireLoadout(user.uid());
        PlayerCardPort.Card card = cards.card(user.uid()).orElse(null);
        refuseByRoomRules(room, card, user.uid(), now);

        RoomSeats.Seated seated = roomSeats.seatPlayer(room, user.uid(), card, loadout,
                RoomSeats.Origin.invite(invite.getFromUid(), invite.getId()));

        // Both checks run while holding the room lock. Retrying acceptance
        // after a manual move must never undo the player's own choice.
        roomSeats.assignInvite(room, seated.player(), invite.getTargetTeamId(), invite.getSeatIndex(), now);
        accept(invite, user.uid());
        return new AcceptedRoomInviteResponseDTO(
                roomInvites.describe(user.uid(), invite, room, loadout.size(), now),
                projections.room(room),
                projections.seat(seated.player(), now));
    }

    private void accept(RoomInvite invite, String uid) {
        invite.setStatus("accepted");
        invite.setAcceptedAt(Instant.now());
        saverSocial.saveRoomInvite(invite);
        // Строка входящих принадлежит переписке, а не комнате: гасит карточку
        // её владелец. Иначе она осталась бы вечно «ждёт ответа», а у значка
        // оказалось бы два писателя из разных областей.
        chat.markRoomInviteAccepted(uid, invite.getId());
    }

    /**
     * Отказ по состоянию приглашения.
     *
     * <p>Три разных кода, потому что человеку нужно разное: истёкшее просят
     * попросить заново, начавшуюся игру — подождать следующей, отозванное не
     * объясняют вовсе.
     */
    private static ApiException refusal(RoomInviteState state) {
        return switch (state) {
            case EXPIRED -> ApiException.of("ROOM_INVITE_EXPIRED", 410);
            case GAME_STARTED -> ApiException.of("ROOM_INVITE_GAME_STARTED", 409);
            default -> ApiException.of("ROOM_INVITE_UNAVAILABLE", 409);
        };
    }

    /** Тот же допуск, что у входа по идентификатору: приглашение его не отменяет. */
    private void refuseByRoomRules(Room room, PlayerCardPort.Card card, String uid, long nowMs) {
        boolean seatExists = getterRoom.getPlayer(room.getId(), uid).isPresent();
        int othersAlive = (int) getterRoom.getPlayers(room.getId()).stream()
                .filter(player -> !player.getUid().equals(uid))
                .filter(player -> RoomPresence.playerAlive(
                        Boolean.TRUE.equals(player.getIsTestBot()),
                        player.getLastSeenAt() == null ? 0L : player.getLastSeenAt(), nowMs))
                .count();
        RoomAccessPolicy.RoomFacts facts = new RoomAccessPolicy.RoomFacts(
                RoomPhase.fromWire(room.getPhase()),
                room.isClosed(),
                Boolean.TRUE.equals(room.getIsPrivate()),
                Boolean.TRUE.equals(room.getRanked()),
                Boolean.TRUE.equals(room.getManagedMatchmaking()),
                Divisions.normalize(room.getDivisionLanguage()),
                Divisions.normalize(RoomProjections.gameLanguage(room)),
                room.effectiveMaxPlayers());
        RoomAccessPolicy.Applicant applicant = new RoomAccessPolicy.Applicant(
                Divisions.normalize(card == null ? null : card.divisionLanguage()), seatExists, false, othersAlive);
        RoomAccessPolicy.refuseSeat(facts, applicant).ifPresent(refused -> {
            throw RoomRefusals.of(refused);
        });
    }
}
