package com.recsys.recengine.personal;

import com.recsys.platform.security.PersonalAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 只接受本人身份和 JSON 前缀，禁止 URL 携带检索词。 */
@RestController
@ConditionalOnProperty(name="recsys.personal.search.enabled",havingValue="true")
public class PersonalSearchController {
    private final PersonalAccess access;
    private final PersonalSearchService search;

    public PersonalSearchController(PersonalAccess access,PersonalSearchService search) {
        this.access=access;
        this.search=search;
    }

    /** 仅返回公开、仍可用的词和版本，禁止浏览器缓存。 */
    @PostMapping(value="/api/me/suggestions",consumes="application/json",produces="application/json")
    public ResponseEntity<PersonalSearchService.Suggestions> suggest(HttpServletRequest request) {
        var p=access.current();
        var n=body(request,"prefix","locale","limit");
        return response(search.suggest(p,text(n,"prefix",64),text(n,"locale",11),number(n,"limit",1,10)),false);
    }
}
