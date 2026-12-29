package com.recsys.common.query;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;

/** 词典发布、联想、模糊召回与离线评测共用的字符切分版本。 */
public final class TitleTerms {
    public static final String VERSION="title-grams-v1";
    private TitleTerms() {}

    /** 宽窄字符和大小写归一，年份和数字保留，超长串不截断。 */
    public static String normalize(String text) {
        if(text==null || text.length()>512) return "";
        String key=QueryTokens.normalize(Normalizer.normalize(text,Normalizer.Form.NFKC)).replace(" ","");
        return key.codePointCount(0,key.length())>128?"":key;
    }

    /** 建库时保留单字，便于三字查询中间一字写错时仍能召回。 */
    public static List<String> indexGrams(String normalized) {
        var terms=new LinkedHashSet<>(grams(normalized));
        if(!terms.isEmpty()) normalized.codePoints().forEach(ch->terms.add(Character.toString(ch)));
        return List.copyOf(terms);
    }

    /** 二至三字符连续片段兼顾中文和拼音。短查询保留单字，以码点计数避免拆分生僻字。 */
    public static List<String> grams(String normalized) {
        int[] letters=normalized.codePoints().toArray();
        if(letters.length>128 || letters.length<1) return List.of();
        var result=new LinkedHashSet<String>();
        int min=letters.length<=3?1:2;
        for(int size=min;size<=3;size++) for(int j=0;j+size<=letters.length;j++) {
            result.add(new String(letters,j,size));
        }
        return List.copyOf(result);
    }
}
