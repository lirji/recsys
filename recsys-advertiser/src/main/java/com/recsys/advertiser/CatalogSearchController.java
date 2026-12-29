package com.recsys.advertiser;

import com.recsys.advertiser.catalog.CatalogHttpPolicy;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

/** 固定路由优先于旧的 /{id}，未启用时也不会被解释为数字详情。 */
@RestController
@RequestMapping(value="/api/advertiser",produces="application/json")
@PreAuthorize("hasAnyRole('ADVERTISER','ADMIN')")
public class CatalogSearchController {
    private final CatalogPages pages;
    private final CatalogHttpPolicy policy;

    public CatalogSearchController(CatalogPages pages, CatalogHttpPolicy policy) {
        this.pages = pages;
        this.policy = policy;
    }

    /** 独立检查当前节点和物理分片；授权在业务写入时再次执行。 */
    @GetMapping("/catalog-capabilities")
    public CatalogHttpPolicy.Capabilities capabilities() {
        return policy.capabilities();
    }

    /** 只查询授权集合中的广告主。 */
    @GetMapping("/search")
    public CatalogPages.Page advertisers(@RequestParam MultiValueMap<String,String> params) {
        return pages.search(null, params);
    }

    /** 校验 owner 的规范十进制形式，防止前导零导致响应归属不匹配。 */
    @GetMapping("/{advertiserId}/ad/search")
    public CatalogPages.Page ads(@PathVariable String advertiserId, @RequestParam MultiValueMap<String,String> params) {
        try {
            long id = Long.parseLong(advertiserId);
            if (id <= 0 || !Long.toString(id).equals(advertiserId)) throw new NumberFormatException();
            return pages.search(id, params);
        } catch (NumberFormatException invalid) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
    }
}
