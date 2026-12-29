package com.recsys.common.personal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 受权试点的身份引用。只有网关接触原始登录声明，其他服务只传作用域内的稳定引用。 */
public record PersonalIdentity(String scope, String subject, String source, String device) {
    public static final String SCENE = "me-v1/";
    public static final String ROLE = "PERSONAL";
    public static final String NO_DEVICE = "-";

    public PersonalIdentity {
        if (scope==null || !scope.matches("[A-Za-z0-9_-]{1,48}") || !digest(subject) || !digest(source)
                || (!NO_DEVICE.equals(device) && !digest(device))) throw new IllegalArgumentException("本人身份不完整");
    }

    /** 网关签名和下游验签共用本人路径，广告单槽与普通管理签名互斥。 */
    public static boolean ownsPath(String path) {
        return path!=null && (path.startsWith("/api/me/") || path.equals("/api/me")
                || path.startsWith("/api/delivery/v1/") || path.equals("/api/delivery/v1"));
    }

    /** 同一用户更换会话不会改变偏好归属。没有可信会话标识时只允许无会话功能。 */
    public static PersonalIdentity fromClaims(String scope,String issuer,String organization,String sub,
                                              String client,String sid) {
        String user=reference("subject",scope,issuer,organization,sub);
        return new PersonalIdentity(scope,user,reference("client",scope,issuer,organization,client),
                sid==null?NO_DEVICE:reference("session",user,client,sid));
    }

    /** 仅用于构造短时内部凭据，设备引用来自已认证的会话声明。 */
    public String scene() { return SCENE+scope+"/"+source+"/"+device; }

    /** 下游从已经验签的场景恢复范围，拒绝普通 edge、服务或测试身份。 */
    public static PersonalIdentity parse(String scope,String subject,String scene) {
        String prefix=SCENE+scope+"/";
        if (scene==null || !scene.startsWith(prefix)) throw new IllegalArgumentException("身份范围不符");
        String[] pair=scene.substring(prefix.length()).split("/",-1);
        if (pair.length!=2) throw new IllegalArgumentException("本人场景不完整");
        return new PersonalIdentity(scope,subject,pair[0],pair[1]);
    }

    /** 先规范校验再按不可出现在字段内的分隔符分域，避免组织和主体拼接碰撞。 */
    public static String reference(String... fields) {
        for(String value:fields) {
            if (value==null || value.isBlank() || value.length()>1024 || !value.strip().equals(value)
                    || value.chars().anyMatch(Character::isISOControl)
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
                throw new IllegalArgumentException("引用字段无效");
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("personal-v1\n"+String.join("\n",fields)).getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** 不在日志输出稳定主体或设备引用。 */
    @Override public String toString() { return "PersonalIdentity[scope="+scope+"]"; }

    private static boolean digest(String text) { return text!=null && text.matches("[a-f0-9]{64}"); }
}
