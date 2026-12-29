package ru.hothat.conference.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.conference.domain.ConferenceRules;
import ru.hothat.conference.domain.ConferenceRules.MemberStatus;
import ru.hothat.conference.store.ConferenceStore;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.realtime.spi.RealtimeChangeBus;

import java.time.Clock;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ConferenceLinks {
    private final ConferenceAccess access;
    private final ConferenceStore store;
    private final RealtimeChangeBus changes;
    private final Clock clock;

    @PreAuthorize("hasAnyRole('USER','GUEST')")
    @Transactional
    public UUID share(HotHatUser user,String id) {
        access.requireHost(id,user.uid());
        return store.lockShareCode(id,true);
    }

    @PreAuthorize("hasAnyRole('USER','GUEST')")
    @Transactional
    public void join(HotHatUser user,String id,UUID invitation) {
        UUID issued=store.lockShareCode(id,false);
        if (issued==null || !issued.equals(invitation)) throw ApiException.of("CONFERENCE_INVITE_REQUIRED",403);
        var opened=access.requireOpen(id);
        String uid=user.uid();
        if (opened.isParticipant(uid)) return;
        var prior=opened.members().stream().filter(m->uid.equals(m.uid()))
                .map(ConferenceStore.MemberRow::status).findFirst().orElse(null);
        if (prior==MemberStatus.REMOVED) throw ApiException.of("CONFERENCE_INVITE_REQUIRED",403);
        var now=clock.instant();
        if(prior!=MemberStatus.INVITED) {
            if(!ConferenceRules.hasRoomFor(opened.participants().size(),opened.invited().size()))
                throw ApiException.of("CONFERENCE_FULL",409);
            store.invite(id,uid,opened.conference().hostUid(),now);
        }
        store.setStatus(id,uid,MemberStatus.MEMBER,now);
        changes.conferenceChanged(id);
        if(prior==MemberStatus.INVITED) changes.socialChanged(uid);
    }
}
