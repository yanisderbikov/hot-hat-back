import unittest
from award_chat import stage, Grant, table, target, fresh_messages


class CeremonyTests(unittest.TestCase):
    def setUp(self):
        self.cast = [{"uid":"a","name":"Рублиша"},{"uid":"b","name":"Шустрик"}]
        self.ctx = dict(awardCast=self.cast, clipOffered=True)

    def test_name_wins_over_open_question(self):
        self.assertEqual(target("Шустрик, как сыграли?",self.cast),"b")
        self.assertEqual(target("Спасибо Рублише!",self.cast),"a")
        self.assertEqual(target("Кто победил?",self.cast),"*")
        self.assertEqual(target("У меня чай",self.cast),"")

    def test_look_and_audio_follow_same_call(self):
        from award_chat import current_look
        look,attack=current_look({"style":dict(background="window",kit="bear",voice="bogdan",event="callfx-1",ends=9)})
        self.assertIn("Париж",look)
        self.assertIn("медведь",look)
        self.assertEqual(attack,("callfx-1","bogdan",9))
        self.assertIsNone(current_look({})[1])

    def test_brief_cues(self):
        self.assertIsNone(stage(self.ctx,"a",59,set()))
        self.assertEqual(stage(self.ctx,"a",51,set())[0],"hello")
        self.assertEqual(stage(self.ctx,"a",30,set())[0],"clip")
        self.assertIsNone(stage(self.ctx,"a",30,{"clip"}))
        self.assertIsNone(stage(dict(self.ctx,clipOffered=False),"b",28,set()))
        self.assertEqual(stage(self.ctx,"a",7,set())[0],"bye")
        self.assertIsNone(stage(self.ctx,"b",16,set()))
        self.assertEqual(stage(self.ctx,"b",4,set())[0],"bye")
        self.assertIsNone(stage(self.ctx,"b",0,set()))
        self.assertIsNone(stage(self.ctx,"c",30,set()))

    def test_audio_gated_by_human_lease_and_end(self):
        g=Grant(60)
        self.assertFalse(g.audible(1))
        g.allow("reply",10)
        self.assertTrue(g.audible(10.5))
        g.human=10.51
        self.assertFalse(g.audible(10.6))
        self.assertTrue(g.complete(10.6))
        self.assertFalse(g.audible(12))
        g.allow("bye",59)
        self.assertFalse(g.audible(60))

    def test_standings(self):
        result=table(dict(standings=[dict(place=2,score=9,team="А",members=[
            dict(name="Ян",ai=False),dict(name="Плут",ai=True)])]))
        self.assertIn("2. А",result)
        self.assertIn("Ян, Плут (бот), 9",result)

    def test_meeting_file_followed_by_question(self):
        state={"updates":[{"id":8,"attachment":{"name":"brief.pdf"}},{"id":9,"text":"Плут, что в файле?"}]}
        self.assertEqual([e["id"] for e in fresh_messages(state,7)],[8,9])
        self.assertEqual(fresh_messages(state,9),[])
        self.assertEqual(fresh_messages({},9),[])

    def test_meeting_direct_address(self):
        from award_chat import meeting_target
        for phrase in ("Алло","Слышишь меня, нет?","Слышно?", "Собери план на неделю"):
            self.assertEqual(meeting_target(phrase,self.cast[:1],"a",1,90),"a")
        self.assertEqual(meeting_target("  ",self.cast[:1],"a",1,5),"")
        self.assertEqual(meeting_target("Саша, ты здесь?",self.cast[:1],"a",3,20),"")

    def test_meeting_group_conversation(self):
        from award_chat import meeting_target
        self.assertEqual(meeting_target("Саша, где смета?",self.cast,"a",3,30),"")
        self.assertEqual(meeting_target("Алло!",self.cast,"a",3,30),"a")
        self.assertEqual(meeting_target("Рублиша, прочитай",self.cast,"a",3,30),"a")
        self.assertEqual(meeting_target("А пример?",self.cast,"a",3,5),"a")
        self.assertEqual(meeting_target("Покажи",self.cast,"a",3,30),"")
