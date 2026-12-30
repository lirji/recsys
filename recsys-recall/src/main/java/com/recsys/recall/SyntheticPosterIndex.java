package com.recsys.recall;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** 独立样板索引，仅按固定图案生成像素，清单中不存在文件路径、链接或媒资正文。 */
public final class SyntheticPosterIndex {
    public record Example(String label,String mediaType,String data) {
        @Override public String toString() { return "Example["+mediaType+"]"; }
    }
    private record Slot(long itemId,String pattern) {}
    private record Manifest(int schema,String source,String scope,String dataset,String space,long expiresAt,
                            int intended,int catalogSize,List<Slot> slots) {}
    private record Poster(long itemId,float[] embedding) {}
    private record Match(long itemId,double similarity) {}
    private enum Pattern {
        SEA("蓝色","蓝色海湾",0x2056ce,0x398adf,"png"),
        SUN("橙色","橙色落日",0xe95725,0xffb33f,"jpg"),
        HILL("绿色","绿色山丘",0x086347,0x2eb45c,"png"),
        DUSK("紫色","紫色暮光",0x6736b6,0xbb49b8,"jpg");
        final String color,label,format;
        final int a,b;
        Pattern(String color,String label,int a,int b,String format) {
            this.color=color;this.label=label;this.a=a;this.b=b;this.format=format;
        }
    }
    private final String pin;
    private final long expires;
    private final LocalPaletteEncoder encoder=new LocalPaletteEncoder();
    private final Map<String,String> approved=new HashMap<>();
    private final List<Poster> posters=new ArrayList<>();
    private final List<Example> examples=new ArrayList<>();
    private final int catalogSize;

    /** 校验实际字节、范围、版本与计划数量，只允许完整索引。 */
    public static SyntheticPosterIndex load(Path file,String pin,String scope,String dataset,long now) throws Exception {
        require(file.isAbsolute() && file.normalize().equals(file) && pin.matches("[a-f0-9]{64}")
                && scope.matches("[A-Za-z0-9_-]{1,48}") && dataset.matches("[0-9a-f]{64}"));
        var json=new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        var m=json.readValue(RecallArtifacts.verifiedBytes(file,pin,16384),Manifest.class);
        require(m.schema==1 && "SYNTHETIC_ONLY".equals(m.source) && scope.equals(m.scope) && dataset.equals(m.dataset)
                && LocalPaletteEncoder.SPACE.equals(m.space) && m.expiresAt>now && m.expiresAt<=now+86_400_000L
                && m.intended==m.slots.size() && m.intended>=2 && m.intended<=Pattern.values().length
                && m.catalogSize>=m.intended);
        return new SyntheticPosterIndex(m,pin);
    }

    private SyntheticPosterIndex(Manifest input,String pin) throws Exception {
        this.pin=pin;
        this.expires=input.expiresAt;
        this.catalogSize=input.catalogSize;
        var items=new HashSet<Long>();
        var patterns=EnumSet.noneOf(Pattern.class);
        for(var slot:input.slots) {
            Pattern pattern=Pattern.valueOf(slot.pattern);
            require(items.add(slot.itemId) && slot.itemId>0 && patterns.add(pattern));
            var poster=draw(pattern,false);
            var query=draw(pattern,true);
            posters.add(new Poster(slot.itemId,encoder.embedImage(poster)));
            var type=LocalPaletteEncoder.media(query);
            approved.put(digest(query),type);
            examples.add(new Example(pattern.label,type,Base64.getEncoder().encodeToString(query)));
        }
        // 探针使用另一份尺寸和形状都不同的样板。图图与有限色词的文图验证必须同时通过。
        for(int i=0;i<examples.size();i++) {
            var slot=input.slots.get(i);
            var example=examples.get(i);
            byte[] query=Base64.getDecoder().decode(example.data);
            require(nearest(encoder.embedImage(query),1).equals(List.of(slot.itemId)));
            // 色词不携带图案位置，仅验同色海报首位和基础相似度。图像查询仍保留更高的空间匹配要求。
            require(nearest(encoder.embedText(Pattern.valueOf(slot.pattern).color),1,.80).equals(List.of(slot.itemId)));
        }
    }

    /** 样板和预览由同一固定版本生成，查询尺寸和图案扰动独立于海报。 */
    private static byte[] draw(Pattern pattern,boolean query) throws IOException {
        int w=query?144:180,h=query?108:144;
        var image=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        var g=image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            g.setPaint(new GradientPaint(0,0,new Color(pattern.a),0,h,new Color(pattern.b)));
            g.fillRect(0,0,w,h);
            g.setColor(new Color(255,245,217,205));
            int diameter=h/4;
            g.fillOval(query?w/2:w*3/5,h/5,diameter,diameter);
            g.setColor(new Color(255,255,255,45));
            g.fillOval(-w/4,h*3/5,w,h);
            g.setColor(new Color(0,5,32,48));
            g.fillOval(w/4,h/2,w,h);
            var bytes=new ByteArrayOutputStream();
            try(var stream=new MemoryCacheImageOutputStream(bytes)) {
                require(ImageIO.write(image,pattern.format,stream));
            }
            return bytes.toByteArray();
        } finally { g.dispose();image.flush(); }
    }
    public String version() { return pin; }
    public long expiresAt() { return expires; }
    public int catalogSize() { return catalogSize; }
    public int size() { return posters.size(); }
    /** 仅返回固定的无身份示例，用户提交内容没有任何下载入口。 */
    public List<Example> examples() { return List.copyOf(examples); }

    /** 在解码前按样板字节白名单验证，拒绝任意真实上传和文件尾附加内容。 */
    public String checkedDigest(String media,byte[] image) {
        require(LocalPaletteEncoder.media(image).equals(media));
        String hash=digest(image);
        require(media.equals(approved.get(hash)));
        return hash;
    }

    /** 调用方仅在批准字节进入受限内存后使用。 */
    public float[] encode(String media,byte[] image) {
        checkedDigest(media,image);
        return encoder.embedImage(image);
    }

    /** 跨实例只传递批准样板的摘要，由当前实例重建并立即清理查询向量。 */
    public List<Long> nearestExample(String hash,int limit) {
        for(var sample:examples) {
            byte[] data=Base64.getDecoder().decode(sample.data());
            float[] vector=null;
            try {
                if(!digest(data).equals(hash)) continue;
                vector=encode(sample.mediaType(),data);
                return nearest(vector,limit);
            } finally {
                Arrays.fill(data,(byte)0);
                if(vector!=null) Arrays.fill(vector,0);
            }
        }
        throw new IllegalArgumentException("未授权的样板引用");
    }

    /** 仅在同空间内求余弦，返回稳定名次，不向外公开向量或相似度。 */
    public List<Long> nearest(float[] values,int limit) {
        return nearest(values,limit,.96);
    }
    private List<Long> nearest(float[] values,int limit,double minimum) {
        require(values.length==encoder.dimension() && limit>0 && limit<=128);
        double norm=0;
        for(float x:values) norm+=(double)x*x;
        require(Math.abs(norm-1)<1e-4);
        var matches=new ArrayList<Match>();
        for(var p:posters) {
            double score=0;
            for(int i=0;i<values.length;i++) score+=(double)values[i]*p.embedding[i];
            if(score>=minimum) matches.add(new Match(p.itemId,score));
        }
        return matches.stream().sorted(Comparator.comparingDouble(Match::similarity).reversed().thenComparingLong(Match::itemId))
                .limit(limit).map(Match::itemId).toList();
    }
    private static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void require(boolean valid) {
        if(!valid) throw new IllegalArgumentException("合成图片索引未获准或不完整");
    }
}
