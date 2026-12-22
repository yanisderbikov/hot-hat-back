package ru.hothat.highlight;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class HighlightTitle {
    static String disposition(int game,List<Map<String,Object>> players,boolean vertical){
        var names=new ArrayList<String>();
        int count=0;
        for(var p:players){
            if(Boolean.TRUE.equals(p.get("bot")))continue;
            String name=Objects.toString(p.get("name"),"").replaceAll("[^\\p{L}\\p{N} -]"," ").replaceAll(" +"," ").trim();
            if(name.isBlank())continue;
            count++;
            if(names.size()<3)names.add(name.substring(0,name.offsetByCodePoints(0,Math.min(14,name.codePointCount(0,name.length())))));
        }
        String title="HOT-HAT — Игра "+game+(names.isEmpty()?"":" — "+String.join(", ",names))+(count>names.size()?" и ещё "+(count-names.size()):"")+(vertical?" — 9x16":"");
        while(title.getBytes(StandardCharsets.UTF_8).length>215)title=title.substring(0,title.offsetByCodePoints(title.length(),-1));
        return "attachment; filename=\"HOT-HAT-Game-"+game+(vertical?"-9x16":"")+".mp4\"; filename*=UTF-8''"+
            URLEncoder.encode(title.trim()+".mp4",StandardCharsets.UTF_8).replace("+","%20");
    }
}
