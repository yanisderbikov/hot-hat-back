package ru.hothat.highlight;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** One private, temporary Full HD photograph, never a candidate gameplay shot. */
final class HighlightFinale {
    static final int MS = 2800;
    static final String SEGMENT = "awards";
    private HighlightFinale() {}

    /** No camera data in the fallback. Only standings already shown at the table. */
    static byte[] board(java.util.List<java.util.Map<String,Object>> rows) throws IOException {
        if(rows.isEmpty())return null;
        var image=new java.awt.image.BufferedImage(1920,1080,java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g=image.createGraphics();
        try{
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setPaint(new java.awt.GradientPaint(0,0,new java.awt.Color(0x29214B),1900,1000,new java.awt.Color(0x0E1529)));
            g.fillRect(0,0,1920,1080);
            g.setColor(new java.awt.Color(0x3B365D));
            for(int y=0;y<1080;y+=24)for(int x=0;x<1920;x+=24)g.fillOval(x,y,4,4);
            var ink=new java.awt.Color(0x14162A);
            var gold=new java.awt.Color(0xFFCF36);
            var font=new java.awt.Font("DejaVu Sans",java.awt.Font.BOLD,68);
            g.setColor(gold);g.setFont(font);g.drawString("HOT-HAT",164,140);
            g.setColor(java.awt.Color.WHITE);g.drawString("ИТОГИ ИГРЫ",1170,140);
            int y=220+(5-rows.size())*75;
            for(var row:rows){
                g.setColor(ink);g.fillRoundRect(155,y+10,1620,128,32,32);
                g.setColor("1".equals(String.valueOf(row.get("place")))?gold:new java.awt.Color(0xFFF6DE));
                g.fillRoundRect(148,y,1620,128,32,32);
                g.setColor(ink);g.setFont(font.deriveFont(57f));g.drawString("#"+row.get("place"),208,y+84);
                String name=java.util.Objects.toString(row.get("team_name"),"Команда");
                float size=54;
                while(g.getFontMetrics(font.deriveFont(size)).stringWidth(name)>1070 && size>22)size-=2;
                g.setFont(font.deriveFont(size));g.drawString(name,363,y+82);
                g.setFont(font);String score=String.valueOf(row.get("score"));
                g.drawString(score,1682-g.getFontMetrics().stringWidth(score),y+88);
                y+=151;
            }
        }finally{g.dispose();}
        var bytes=new java.io.ByteArrayOutputStream();ImageIO.write(image,"jpeg",bytes);return bytes.toByteArray();
    }

    static byte[] jpeg(String data) {
        if (data == null || data.length() < 256 || data.length() > 1_000_000) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(data);
            if ((bytes[0]&255)!=255 || (bytes[1]&255)!=216 ||
                (bytes[bytes.length-2]&255)!=255 || (bytes[bytes.length-1]&255)!=217) return null;
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
                try {
                    reader.setInput(input, true, true);
                    if (reader.getWidth(0)!=1920 || reader.getHeight(0)!=1080) return null;
                    // Reject damaged files before handing the still to the editor.
                    reader.read(0).flush();
                    return bytes;
                } finally { reader.dispose(); }
            }
        } catch (IOException | RuntimeException invalid) { return null; }
    }
}
