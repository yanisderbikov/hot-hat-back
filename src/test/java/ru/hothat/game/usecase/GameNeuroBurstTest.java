package ru.hothat.game.usecase;

import org.junit.jupiter.api.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import ru.hothat.common.storage.ObjectStore;
import ru.hothat.config.*;
import ru.hothat.e2e.support.E2EDatabase;
import ru.hothat.game.domain.*;
import ru.hothat.game.domain.weapon.SabotageEngine;
import ru.hothat.game.store.*;
import ru.hothat.support.*;
import ru.hothat.testbot.usecase.NeuroReplacementPilotService;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real SQL, migrations, order transitions and locks. No provider or media network access. */
@Tag("e2e")
class GameNeuroBurstTest {
    @Test @Timeout(90)
    void repeatedOrdersSurviveDuplicatesMixedFailuresAndPlaybackRetries() throws Exception {
        E2EDatabase.ensureExists();
        String schema="burst_"+UUID.randomUUID().toString().replace("-","");
        var admin=new JdbcTemplate(new DriverManagerDataSource(E2EDatabase.url(),"hothat","hothat"));
        admin.execute("CREATE SCHEMA "+schema);
        try {
            var source=new DriverManagerDataSource(E2EDatabase.url()+"?currentSchema="+schema,"hothat","hothat");
            var setup=new ResourceDatabasePopulator();
            for(String script:List.of("V25__neuro_replacement_job","V26__neuro_replacement_history","V36__neuro_game_orders","V37__neuro_game_custom_scene",
                    "V38__neuro_game_test_timing","V39__neuro_game_observed_timing","V40__neuro_game_on_demand_capture",
                    "V41__neuro_playback_delivery_report","V54__neuro_capture_claim","V59__game_receipts","V60__game_reference_preparation","V61__neuro_scene_receipts"))
                setup.addScript(new ClassPathResource("db/migration/"+script+".sql"));
            setup.execute(source);
            runRoom(source,false);
            runRoom(source,true);
            runRoom(source,false,true);
            runRoom(source,true,true);
        } finally {admin.execute("DROP SCHEMA "+schema+" CASCADE");}
    }

    private void runRoom(DriverManagerDataSource source,boolean mixed) throws Exception {
        runRoom(source,mixed,false);
    }
    private void runRoom(DriverManagerDataSource source,boolean mixed,boolean prepare) throws Exception {
        var db=new JdbcTemplate(source);
        var tx=new DataSourceTransactionManager(source);
        var transaction=new TransactionTemplate(tx);
        String room="hat-0123456789abcd"+(prepare?"1":"0")+(mixed?"a":"f");
        var clock=TestClock.at(System.currentTimeMillis());
        var random=new PredictableRandom();
        var engine=new MatchEngine(clock,random);
        var state=new MatchState(room,true,mixed,false,mixed?Set.of(Matches.BOB):Set.of(),60);
        var roster=new LinkedHashMap<String,List<String>>();
        roster.put(Matches.RED,List.of(Matches.ANN,Matches.BOB));
        var players=new HashMap<String,MatchPlayer>();
        var users=new ArrayList<HotHatUser>();
        for(int i=0;i<8;i+=2){
            String team="team-"+i;
            roster.put(team,List.of("u"+i,"u"+(i+1)));
            for(String uid:roster.get(team)){
                var p=new MatchPlayer(uid,uid,team,false);
                p.setArsenal(WeaponRegistry.baseArsenal());
                players.put(uid,p);
                users.add(new HotHatUser(uid,"","",false,false,false));
            }
        }
        players.put(Matches.ANN,new MatchPlayer(Matches.ANN,"Ann",Matches.RED,false));
        var target=new HotHatUser(Matches.ANN,"","",false,false,false);
        var matches=mock(MatchStore.class);
        var session=mock(MatchSession.class);
        when(matches.open(room)).thenReturn(session);
        when(matches.read(room)).thenReturn(state);
        when(matches.readSession(room)).thenReturn(session);
        when(session.state()).thenReturn(state);
        when(session.player(anyString())).thenAnswer(c->players.get(c.getArgument(0,String.class)));
        when(session.findPlayer(anyString())).thenAnswer(c->Optional.ofNullable(players.get(c.getArgument(0,String.class))));
        var pilot=mock(NeuroReplacementPilotService.class);
        var storage=mock(ObjectStore.class);
        when(pilot.gamePhotoReady()).thenReturn(true);
        when(storage.get(anyString())).thenReturn(new byte[]{1,2});
        var submitted=ConcurrentHashMap.<String>newKeySet();
        var failures=new HashSet<String>();
        var firstPoll=new AtomicBoolean(true);
        when(pilot.startGamePhotoNative(anyString(),anyString(),anyString(),nullable(String.class),any(byte[].class),anyString()))
            .thenAnswer(c->{assertTrue(submitted.add(c.getArgument(1,String.class)));return Map.of("status","processing");});
        when(pilot.statusByJob(anyString(),anyString())).thenAnswer(c->{
            if(firstPoll.getAndSet(false))throw new IllegalStateException("one temporary read failure");
            return failures.contains(c.getArgument(1,String.class))?Map.of("status","failed","error","NEURO_TEST_ERROR"):Map.of("status","ready");
        });
        var events=mock(ApplicationEventPublisher.class);
        var service=new GameNeuroService(uid -> true,db,matches,new SabotageEngine(clock,random),pilot,storage,events,clock);
        ReflectionTestUtils.setField(service,"enabled",true);
        ReflectionTestUtils.setField(service,"mixedTestEnabled",true);
        ReflectionTestUtils.setField(service,"transactions",tx);
        when(pilot.startPreparedGamePhoto(anyString(),anyString(),anyString(),nullable(String.class),anyString(),anyString()))
            .thenAnswer(c->{assertTrue(submitted.add(c.getArgument(1,String.class)));return Map.of("status","processing");});
        String lease=UUID.randomUUID().toString();
        var media=new MockMultipartFile("video","sample.webm","video/webm",new byte[]{1,2});
        var voice=mixed?new MockMultipartFile("voice","speech.wav","audio/wav",new byte[]{2,3}):null;
        if(prepare){
            var classic=new MatchState(room,false,false,false,Set.of(),60);
            when(session.state()).thenReturn(classic);
            assertThrows(ApiException.class,()->service.prepare(target,room,1,true,lease));
            when(session.state()).thenReturn(state);
            if(mixed){
                var owner=new HotHatUser(target.uid(),"owner@example.org","",true,true,false);
                ReflectionTestUtils.setField(service,"primaryOwnerEmail","OWNER@example.org");
                assertEquals(true,service.prepare(owner,room,1,true,lease).get("manual"));
                assertEquals(false,service.prepare(owner,room,1,false,lease).get("claimed"));
            }
            assertEquals(false,service.prepare(target,room,1,false,lease).get("claimed"));
            assertThrows(ApiException.class,()->service.saveSample(target,room,1,lease,media,voice));
            assertThrows(ApiException.class,()->service.prepare(target,room,2,true,lease));
            String old=UUID.randomUUID().toString();
            var delegate=new HotHatUser(target.uid(),"second@example.org","",true,true,false);
            assertEquals(true,service.prepare(delegate,room,1,true,old).get("claimed"));
            service.playerLeft(new ru.hothat.room.spi.RoomPlayerLeft(room,target.uid()));
            MatchPlayer leaving=players.remove(target.uid());
            assertThrows(ApiException.class,()->service.prepare(target,room,1,true,old));
            players.put(target.uid(),leaving);
            var primary=new HotHatUser(target.uid(),"owner@example.org","",true,true,false);
            assertEquals(true,service.prepare(primary,room,1,true,lease,mixed).get("claimed"));
            service.releasePreparation(target,room,1,old);
            assertThrows(ApiException.class,()->service.saveSample(target,room,1,old,media,voice));
            assertEquals(false,service.prepare(target,room,1,true,UUID.randomUUID().toString()).get("claimed"));
            assertEquals(true,service.prepare(target,room,1,false,lease).get("splitVoice"));
            if(!mixed)service.saveSample(target,room,1,lease,media,voice);
        }
        engine.start(state,List.copyOf(roster.keySet()),roster,Matches.names(),List.of("лес","небо"));
        engine.beginTurn(state,Matches.ANN);
        if(!prepare)transaction.executeWithoutResult(s->service.consent(target,room));
        else{
            assertEquals(!mixed,service.prepare(target,room,1,false,lease).get("ready"));
            assertThrows(ApiException.class,()->service.prepare(target,room,2,true,lease));
        }
        String[] presets={"boiling","frutini","ketchup","syrup","custom"};
        var pool=Executors.newFixedThreadPool(8);
        try{
            for(int wave=0;wave<3;wave++){
                clock.set(System.currentTimeMillis());state.setTurnStartedAtMs(clock.millis());
                state.setTurnId("turn-"+wave);
                boolean queued=prepare&&(!mixed||wave>0);
                if(queued)state.setTurnStartedAtMs(clock.millis()-48000);
                var gate=new CyclicBarrier(8);
                var results=new ArrayList<Future<String>>();
                for(int i=0;i<8;i++){
                    var user=users.get(i);
                    if(wave>0)players.get(user.uid()).grant("replacement",RewardRules.forScore(6).get("replacement"));
                    var id=UUID.randomUUID().toString();
                    String preset=presets[(wave+i)%5];
                    String text="custom".equals(preset)?"Улыбается и говорит «Я знаю это слово»":null;
                    results.add(pool.submit(()->{
                        gate.await(10,TimeUnit.SECONDS);
                        for(int n=0;n<2;n++){
                            var job=transaction.execute(s->service.order(user,room,id,preset,target.uid(),text));
                            assertEquals(id,job.get("id"));assertEquals(queued?"queued":"capturing",job.get("status"));
                        }
                        return id;
                    }));
                }
                var ids=new ArrayList<String>();
                for(var f:results)ids.add(f.get(20,TimeUnit.SECONDS));
                // Distinct senders may share a target. Even an unlimited sender
                // cannot start a second order until the first has left the queue.
                if(mixed){
                    var second=assertThrows(ApiException.class,()->transaction.execute(txStatus->
                            service.order(users.get(0),room,UUID.randomUUID().toString(),"syrup",target.uid(),null)));
                    assertEquals("NEURO_GAME_BUSY",second.getCode());
                    assertEquals(1,db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE room_id=? AND requester_uid=? AND state IN ('queued','capturing','starting','processing')",
                            Integer.class,room,users.get(0).uid()));
                }
                if(prepare){
                    if(wave==0){
                        if(mixed){
                            // Silence can last longer than the first device lease.
                            db.update("UPDATE neuro_game_consent SET prepare_until=now()-interval '5 seconds' WHERE room_id=?",room);
                            assertThrows(ApiException.class,()->service.saveSample(target,room,1,lease,media,voice));
                            db.update("UPDATE neuro_game_order SET capture_deadline_at=now()+interval '25 seconds' WHERE room_id=?",room);
                            assertTrue(submitted.isEmpty());
                            verifyNoInteractions(events);
                            assertEquals(true,service.panel(target,room).get("referenceRequested"));
                            assertEquals(false,service.panel(users.get(0),room).get("referenceRequested"));
                            assertEquals(true,((Map<?,?>)((List<?>)service.panel(users.get(0),room).get("jobs")).get(0)).get("waitingForReference"));
                            assertEquals(true,service.prepare(target,room,1,false,lease).get("claimed"));
                            assertEquals(8,db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE room_id=? AND capture_deadline_at>now()+interval '80 seconds'",Integer.class,room));
                        }
                        for(int n=0;n<2;n++)service.saveSample(target,room,1,lease,media,voice);
                        assertEquals(true,service.panel(target,room).get("hasReference"));
                    }
                    assertEquals(false,service.panel(target,room).get("referenceRequested"));
                    // A delayed sample wakes the worker once for eight orders. A prebuilt one
                    // emits one wake per distinct order, even if the HTTP request was retried.
                    verify(events,times(mixed&&wave==0?1:8)).publishEvent(any(GameNeuroService.OrdersQueued.class));
                    clearInvocations(events);
                    state.setTurnStartedAtMs(clock.millis());
                    assertEquals(1,db.queryForObject("SELECT count(DISTINCT reference_key) FROM neuro_game_order WHERE room_id=?",Integer.class,room));
                    if(wave==0){
                        var resolver=new NeuroReplacementPilotService(new com.fasterxml.jackson.databind.ObjectMapper());
                        resolver.setJdbcTemplate(db);
                        String selected=db.queryForObject("SELECT reference_key FROM neuro_game_order WHERE id=?",String.class,ids.get(0));
                        String own="neuro-replacements/game-samples/"+UUID.randomUUID()+".webm";
                        db.update("INSERT INTO neuro_game_reference(room_id,game_number,player_uid,object_key,content_type) VALUES (?,1,?,?,'video/webm')",
                            room,users.get(0).uid(),own);
                        try{
                            assertEquals(List.of(own),(List<?>)ReflectionTestUtils.invokeMethod(resolver,"comparisonKeys",
                                ids.get(0),users.get(0).uid(),selected+"-voice.wav"));
                            assertEquals(List.of(),(List<?>)ReflectionTestUtils.invokeMethod(resolver,"comparisonKeys",
                                ids.get(0),users.get(0).uid(),own+"-voice.wav"));
                            assertEquals(List.of(),(List<?>)ReflectionTestUtils.invokeMethod(resolver,"comparisonKeys",
                                ids.get(0),users.get(1).uid(),selected+"-voice.wav"));
                        }finally{
                            db.update("DELETE FROM neuro_game_reference WHERE room_id=? AND player_uid=?",room,users.get(0).uid());
                        }
                    }
                }else{
                    var claim=UUID.randomUUID().toString();
                    for(int n=0;n<2;n++)assertEquals(ids,transaction.execute(s->service.captureStartGroup(target,room,ids.get(0),ids,claim)));
                    var file=new MockMultipartFile("file","capture.webm","video/webm",new byte[]{1,2});
                    for(int n=0;n<2;n++)service.captureUpload(target,room,ids.get(0),ids,file);
                }
                if(wave==1)failures.add(ids.get(7));
                if(prepare){
                    // No scheduled poll. Submit the entire batch to the real single-thread dispatch.
                    for(int i=0;i<8;i++)service.dispatchAfterCommit(new GameNeuroService.OrdersQueued());
                    var worker=(ExecutorService)ReflectionTestUtils.getField(service,"neuroWorker");
                    worker.submit(()->{}).get(10,TimeUnit.SECONDS);
                }else service.work();
                assertEquals((wave+1)*8,submitted.size());
                service.work();
                if(wave==0)assertEquals(7,db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE room_id=? AND state='ready'",Integer.class,room));
                service.work();service.work();
                for(int i=0;i<8;i++){
                    String id=ids.get(i);
                    assertEquals(failures.contains(id)?"failed":"ready",db.queryForObject("SELECT state FROM neuro_game_order WHERE id=?",String.class,id));
                    assertEquals(mixed?wave+1:(i==7&&wave>0?1:0),players.get(users.get(i).uid()).ammo("replacement"));
                }
                if(wave==0&&!mixed){
                    var e=assertThrows(ApiException.class,()->transaction.execute(s->service.order(users.get(0),room,UUID.randomUUID().toString(),"boiling",target.uid(),null)));
                    assertEquals("NO_AMMO",e.getCode());
                }
                if(wave==2){
                    var id=ids.get(0);
                    for(boolean played:List.of(false,true)){
                        transaction.executeWithoutResult(s->service.apply(users.get(0),room,id));
                        String event=state.getLastEvent().id();
                        if(mixed){
                            assertThrows(ApiException.class,()->service.scene(room,id,"different"));
                            service.scene(room,id,event);
                            for(int ack=0;ack<2;ack++) transaction.executeWithoutResult(s->
                                service.sceneResult(users.get(0),room,id,event,true,null));
                            assertEquals(0,db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE id=? AND played_at IS NOT NULL",Integer.class,id));
                            transaction.executeWithoutResult(s->service.sceneResult(target,room,id,event,played,"NEURO_PLAYBACK_INTERRUPTED"));
                        }else transaction.executeWithoutResult(s->service.playbackResult(target,room,id,event,played,"NEURO_PLAYBACK_INTERRUPTED"));
                        if(!played)assertEquals(0L,state.getLocks().replacementUntil());
                        if(played)clock.advance(18001);
                    }
                    assertEquals(1,db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE id=? AND playback_attempts=2 AND played_at IS NOT NULL",Integer.class,id));
                    assertEquals(24,submitted.size());
                }
            }
            if(prepare){
                verify(pilot,times(1)).prepareGameSample(anyString(),any(byte[].class),eq("video/webm"),eq(mixed?new byte[]{2,3}:null));
                verifyNoInteractions(storage);
                var stranger=new HotHatUser("outside","","",true,false,false);
                var owner=new HotHatUser("owner","","",true,true,false);
                assertThrows(ApiException.class,()->service.arsenal(stranger,true,0));
                assertTrue(((List<?>)service.arsenal(owner,false,0).get("items")).isEmpty());
                assertEquals(24,((List<?>)service.arsenal(owner,true,0).get("items")).size());
                assertTrue((boolean)service.arsenal(owner,true,0).get("more"));
                String id=db.queryForObject("SELECT id FROM neuro_game_order WHERE room_id=? AND state='ready' AND played_at IS NULL LIMIT 1",String.class,room);
                assertThrows(ApiException.class,()->service.preview(stranger,id));
                service.preview(target,id);service.preview(owner,id);
                String lost=db.queryForObject("SELECT id FROM neuro_game_order WHERE room_id=? AND state='failed' LIMIT 1",String.class,room);
                db.update("UPDATE neuro_game_order SET failure_code='NEURO_GAME_PROVIDER_STATUS_UNCERTAIN',created_at=now() WHERE id=?",lost);
                assertTrue(((List<?>)service.arsenal(owner,true,0).get("items")).stream()
                    .anyMatch(o->lost.equals(((Map<?,?>)o).get("id")) && "failed".equals(((Map<?,?>)o).get("status"))));
                db.update("INSERT INTO neuro_replacement_job(job_id,room_id,owner_uid,state,final_video_key) SELECT id,room_id,requester_uid,'ready','stored.mp4' FROM neuro_game_order WHERE id=?",lost);
                service.work();
                assertEquals("ready",db.queryForObject("SELECT state FROM neuro_game_order WHERE id=?",String.class,lost));
                assertTrue(service.history(target).stream().anyMatch(o->o.get("id").equals(id)&&!o.containsKey("scenario")));
                assertTrue(((List<?>)service.arsenal(target,false,0).get("items")).stream().allMatch(o->"target".equals(((Map<?,?>)o).get("role"))));
                assertTrue(((List<?>)service.arsenal(users.get(0),false,0).get("items")).stream().allMatch(o->"requester".equals(((Map<?,?>)o).get("role"))));
                return;
            }
            verify(storage,times(3)).get(anyString());
            verify(storage,times(3)).put(anyString(),any(byte[].class),eq("video/webm"));
        } finally {pool.shutdownNow();service.shutdownNeuroWorker();}
    }
}
