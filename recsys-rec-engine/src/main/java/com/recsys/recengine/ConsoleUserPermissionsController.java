package com.recsys.recengine;

import com.recsys.platform.security.ResourceAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 只返回登录主体在指定对象上的按钮权限。执行时各写服务仍独立重验。 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
public class ConsoleUserPermissionsController {
    private final ResourceAccess access;

    public ConsoleUserPermissionsController(ResourceAccess access) {
        this.access = access;
    }

    public record Actions(String userId, boolean editInterests, boolean report) {}

    /** 不访问业务库，不透露用户是否存在。 */
    @GetMapping("/api/user/{id}/permissions")
    public Actions actions(@PathVariable long id) {
        return new Actions(Long.toString(id), access.userAction(id, "edit_interests"),
                access.userAction(id, "report"));
    }
}
