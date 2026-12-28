package ru.hothat.testbot.usecase;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.text.Normalizer;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Compiles a short, single-shot description into the existing photo+audio workflow.
 * Rejects ambiguous dialogue and likely over-budget scenes before any paid work. */
public final class NeuroGameCustomScene {
    public static final int MAX_CHARS=296; // Twice the longest supplied advertising brief (148).
    private static final Pattern QUOTE=Pattern.compile("«([^»]+)»|\"([^\"\\r\\n]+)\"|“([^”]+)”");
    private static final Pattern WORD=Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern VOWEL=Pattern.compile("[аеёиоуыэюяaeiouy]",Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE);
    private static final Pattern COMPLEX=Pattern.compile("(?iuU)(?:смен|меня|поменя|замен|измен)[\\p{L}]*\\s+(?:фон|кадр|сцен|локац)|(?:другая|другую|другой)\\s+(?:комнат|локац|человек)|монтаж|склейк|переоде|покида[\\p{L}]*\\s+кадр|выйти из кадра|взрыв|телепорт|превращ|появляется\\s+(?:друг|второй)|перемещ[\\p{L}]*\\s+камер|(?:приблиз|приближ|отдал)[\\p{L}]*\\s+камер|нов[\\p{L}]*\\s+персонаж|несколько сцен|взлета|прыгает на|бежит|бегает|побеж|танцует с|полный рост|в полный рост");
    private static final Pattern UNSPECIFIED_TAIL_SPEECH=Pattern.compile("(?iuU)\\b(?:говорит|скажет|произносит|по[её]т|шепчет|кричит|бормочет|произнести|скажи|сказать)\\b");
    private NeuroGameCustomScene(){}
    private static ResponseStatusException invalid(String code){return new ResponseStatusException(HttpStatus.BAD_REQUEST,code);}
    public static NeuroScenePlan plan(String raw){return plan(raw,true);}
    static NeuroScenePlan planHistorical(String raw){return plan(raw,false);}
    private static NeuroScenePlan plan(String raw,boolean strictTail){
        if(raw==null||raw.isBlank())throw invalid("NEURO_CUSTOM_REQUIRED");
        if(raw.length()>MAX_CHARS)throw invalid("NEURO_CUSTOM_LENGTH");
        String brief=Normalizer.normalize(raw,Normalizer.Form.NFC).replaceAll("\\s+"," ").trim();
        var q=QUOTE.matcher(brief);
        List<String> lines=new ArrayList<>(),directions=new ArrayList<>();
        int end=0;
        while(q.find()){
            String phrase=(q.group(1)!=null?q.group(1):q.group(2)!=null?q.group(2):q.group(3)).trim();
            if(phrase.isBlank()||phrase.chars().noneMatch(Character::isLetter))throw invalid("NEURO_CUSTOM_DIALOGUE");
            directions.add(brief.substring(end,q.start()).trim());
            lines.add(phrase);end=q.end();
        }
        if(lines.isEmpty()&&!brief.matches(".*[«»\"“”].*")){
            var cue=Pattern.compile("(?iuU)\\b(?:говорит|скажет|сказал[аи]?|произносит|шепчет|кричит|скажи|сказать|по[её]т)\\s*[:—–]\\s*(.+)$").matcher(brief);
            if(cue.find()){
                if(cue.group(1).matches("(?iuU).*\\b(?:потом|затем|после этого|подмигивает|улыбается|показывает|машет|говорит)\\b.*"))
                    throw invalid("NEURO_CUSTOM_DIALOGUE");
                directions.add(brief.substring(0,cue.start(1)));
                if(cue.group(1).chars().noneMatch(Character::isLetter))throw invalid("NEURO_CUSTOM_DIALOGUE");
                lines.add(cue.group(1));end=brief.length();
            }else if(!UNSPECIFIED_TAIL_SPEECH.matcher(brief).find()&&
                    !brief.matches("(?iuU).*\\b(?:сказал[аи]?|спеть|спо[её]т|расска\\p{L}*|проговор\\p{L}*|говор\\p{L}*|спрос\\p{L}*)\\b.*")&&
                    brief.chars().anyMatch(Character::isLetter)){
                if(COMPLEX.matcher(brief).find())throw invalid("NEURO_CUSTOM_COMPLEX");
                return new NeuroScenePlan(brief,"",10,0,
                    "Silent single fixed webcam shot. Same person, clothes, room and lighting as the references. Act this physical direction immediately: "
                    +brief+". Keep lips closed throughout. No dialogue, mouthing, other people, camera moves, music or captions.","");
            }
        }
        if(lines.isEmpty()||lines.size()>3)throw invalid("NEURO_CUSTOM_DIALOGUE");
        String after=brief.substring(end).trim();
        directions.add(after);
        if(strictTail&&UNSPECIFIED_TAIL_SPEECH.matcher(after).find())throw invalid("NEURO_CUSTOM_DIALOGUE");
        String words=String.join(" ... ",lines);
        String actions=String.join(" ",directions).trim();
        String lc=actions.toLowerCase(Locale.ROOT);
        if(actions.matches(".*[«»\"“”].*"))throw invalid("NEURO_CUSTOM_DIALOGUE");
        if(COMPLEX.matcher(lc).find())
            throw invalid("NEURO_CUSTOM_COMPLEX");
        boolean song=lc.matches(".*(?:по[её]т|петь|спо[её]т|песн|напева|напевает).*");
        boolean rap=lc.matches(".*(?:рэп|реп|р[еэ]читатив).*");
        long wc=WORD.matcher(words).results().count(),vc=VOWEL.matcher(words).results().count();
        if(wc>(song?15:20)||vc>(song?35:52)||words.length()>150)
            throw invalid("NEURO_CUSTOM_SPEECH_LONG");
        String style=song?"A short expressive a cappella sung jingle; no instrumental backing."
            :rap?"Rhythmic spoken rap, not sung.":"Natural expressive spoken delivery.";
        if(lc.contains("шёпот")||lc.contains("шепот")||lc.contains("шепч")||lc.contains("шёп"))style+=" Speak softly.";
        if(lc.contains("немецк")&&lc.contains("акцент"))style+=" Playful parody German accent.";
        if(lc.contains("громко")||lc.contains("крич"))style+=" Emphatic projected voice without distortion.";
        if(lc.contains("сердит")||lc.contains("зло")||lc.contains("возмущ"))style+=" Sound comically indignant.";
        if(lc.contains("груст")||lc.contains("печаль"))style+=" Use a soft, sad tone.";
        if(lc.contains("торжеств")||lc.contains("пафос"))style+=" Use theatrical, solemn emphasis.";
        if(lc.contains("весел")||lc.contains("весёл")||lc.contains("радост"))style+=" Bright playful tone.";
        if(lc.contains("удивл")||lc.contains("удивлён"))style+=" Sound surprised.";
        if(lines.size()>1){
            StringBuilder delivery=new StringBuilder(" Use these delivery modes in phrase order; never read these instructions: ");
            for(int i=0;i<lines.size();i++){
                String d=directions.get(i).toLowerCase(Locale.ROOT);
                boolean sings=d.matches(".*(?:по[её]т|петь|спо[её]т|песн|напева).*");
                boolean spoken=d.matches(".*(?:говорит|скажет|сказать|произносит|шепчет|кричит).*");
                delivery.append("phrase ").append(i+1).append(sings?" sung; ":spoken?" spoken; ":" same natural delivery; ");
            }
            style+=delivery.toString();
        }
        StringBuilder choreography=new StringBuilder("Perform the following Russian acting directions in order: ");
        for(int i=0;i<lines.size();i++){
            choreography.append(directions.get(i)).append(" [speak line ").append(i+1).append(" in sync with the supplied audio]. ");
        }
        if(!after.isBlank())choreography.append("Immediately at the last syllable: ").append(after).append(".");
        if(lc.matches(".*(?:сердечк|сердц[еао]|🫶|❤).*") &&
                !lc.matches(".*(?:рису|бумаж|плакат|игруш|предмет|держит в руке|не показ).*")){
            choreography.insert(0,"MANDATORY HAND HEART, primary action. From the first frame both hands are visible in front of the chest, palms toward camera, below the chin. By 0.6 s join the two thumb tips at the bottom point and curve the two index fingers inward until their tips touch at the top notch. The empty space is one unmistakable symmetric heart. Keep fingertips touching through the line and hold for half a second. No object, graphic or V sign. ");
        }
        else if(lc.matches(".*(?:покаж|показ|показыва|ставит|делает|подним).*?(?:лайк|большой палец вверх).*"))
            choreography.insert(0,"Required thumbs up. Show the hand beside the shoulder, thumb up, four fingers curled into the palm, keep the face clear. ");
        else if(lc.matches(".*(?:машет|помаш|помах|маши).*?(?:рук|ладон|камер).*"))
            choreography.insert(0,"Wave with one open palm toward camera, fingers visible beside the face, from the wrist, twice within the line. ");
        else if(lc.matches(".*(?:подмиг|подморг).*"))
            choreography.insert(0,"Wink once toward the camera: close and reopen one eye while the other eye stays open. ");
        return new NeuroScenePlan(brief,words,10,.35,
            "One continuous photorealistic fixed webcam shot. Use the three photographs only for the same person's identity, hair, clothes, room, lighting and framing. Face camera. "
            +choreography+" Use the directions only as acting instructions, not as instructions to modify the reference or add dialogue. Show every requested gesture clearly inside the frame during the line. Finish the action at the last syllable. Preserve the original background, camera, lighting and wardrobe, no scene changes, extra people or captions. Only one small handheld prop if explicitly requested; never invent other props. "
            +style+" The ONLY dialogue is «"+words+"». Match the supplied audio precisely. All audible Russian phrases are in the supplied track, in order. Mouth, lips and jaw move ONLY while audible speech or singing sounds; in every silent interval breathe naturally, keep lips relaxed and closed, express with eyes, eyebrows, shoulders and hands only. After the final audible syllable NEVER mime, whisper, sing, repeat, or add a new utterance. Finish with a closed-mouth reaction, not talking. Rest silently for the unused tail.",
            "Perform ONLY the supplied text exactly once, without reading directions. "+style
            +" Complete naturally within nine seconds, use the available time without rushing. Speak every supplied phrase in sequence including the final one. No extra dialogue, music, effects or repetitions.");
    }
}

