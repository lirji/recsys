package com.recsys.recall;

import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.query.TitleTerms;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;

/** 仅限本机合成样板。16×16 空间网格的三色均值保留颜色和位置，不将其当作 BGE 或真实海报的语义空间。 */
public final class LocalPaletteEncoder implements EmbeddingClient {
    public static final int MAX_BYTES=5*1024*1024;
    public static final long MAX_PIXELS=16_000_000;
    public static final String SPACE="lab-rgb-16x16-l2-v1";
    private static final int GRID=16;
    private static final byte[] PNG={(byte)137,80,78,71,13,10,26,10};

    @Override public String indexSpace() { return SPACE; }
    @Override public String modelName() { return SPACE; }
    @Override public boolean localOnly() { return true; }
    @Override public int dimension() { return GRID*GRID*3; }

    /** 文图探针仅支持样板调色板标注，未知文本拒绝编码。 */
    @Override public float[] embedText(String text) {
        int rgb=switch(TitleTerms.normalize(text)) {
            case "蓝色","blue" -> 0x245dcb;
            case "橙色","orange" -> 0xf18134;
            case "绿色","green" -> 0x159056;
            case "紫色","purple" -> 0x893fbe;
            default -> throw new IllegalArgumentException("合成调色板不支持此文本");
        };
        float[] data=new float[dimension()];
        for(int i=0;i<data.length;i+=3) add(data,i,rgb);
        return normalize(data);
    }

    /** 在任何解码、缩放或大块分配前验证字节上限和真实格式。 */
    public static String media(byte[] image) {
        require(image!=null && image.length>=16 && image.length<=MAX_BYTES);
        if(Arrays.equals(PNG,0,8,image,0,8)) return "image/png";
        if((image[0]&255)==255 && (image[1]&255)==216 && (image[2]&255)==255) return "image/jpeg";
        throw invalid();
    }

    /** 只使用内存输入流，禁止磁盘缓存。读取尺寸后再解码首帧，仅保留像素统计，不转发 EXIF。 */
    @Override public float[] embedImage(byte[] image) {
        String type=media(image);
        try(var data=new MemoryCacheImageInputStream(new ByteArrayInputStream(image))) {
            var candidates=ImageIO.getImageReaders(data);
            require(candidates.hasNext());
            var reader=candidates.next();
            BufferedImage decoded=null;
            try {
                var format=reader.getFormatName();
                require(type.equals("image/png")?"png".equalsIgnoreCase(format):"jpeg".equalsIgnoreCase(format));
                reader.setInput(data,true,true);
                int width=reader.getWidth(0),height=reader.getHeight(0);
                require(width>=GRID && height>=GRID && (long)width*height<=MAX_PIXELS && width<=16384 && height<=16384);
                decoded=reader.read(0);
                require(decoded!=null && decoded.getWidth()==width && decoded.getHeight()==height);
                var out=new float[dimension()];
                int[] counts=new int[GRID*GRID];
                for(int y=0;y<height;y++) {
                    require(!Thread.currentThread().isInterrupted());
                    for(int x=0;x<width;x++) {
                        int cell=y*GRID/height*GRID+x*GRID/width;
                        int rgb=decoded.getRGB(x,y);
                        require((rgb>>>24)==255);
                        add(out,3*cell,rgb);
                        counts[cell]++;
                    }
                }
                for(int i=0;i<out.length;i++) out[i]/=counts[i/3];
                return normalize(out);
            } finally {
                if(decoded!=null) decoded.flush();
                reader.dispose();
            }
        } catch(IOException|RuntimeException malformed) { throw invalid(); }
    }

    private static void add(float[] data,int i,int rgb) {
        data[i]+=(rgb>>>16)&255;
        data[i+1]+=(rgb>>>8)&255;
        data[i+2]+=rgb&255;
    }
    private static float[] normalize(float[] data) {
        double sum=0;
        for(float f:data) sum+=(double)f*f;
        require(Double.isFinite(sum) && sum>0);
        double norm=Math.sqrt(sum);
        for(int i=0;i<data.length;i++) data[i]/=norm;
        return data;
    }
    private static void require(boolean valid) { if(!valid) throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("图片格式或尺寸不可用"); }
}
