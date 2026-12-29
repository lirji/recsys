package com.recsys.recengine.personal;

import com.recsys.platform.security.PersonalAccess;
import com.recsys.recall.SyntheticPosterIndex;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import static com.recsys.platform.web.PersonalRequests.*;

/** 只接受短时隔离样板，原始文件名、任何 URL 及额外参数都不属于协议。 */
@RestController
@RequestMapping(produces="application/json")
@ConditionalOnProperty(name={"recsys.personal.images.enabled","recsys.personal.search.enabled"},havingValue="true")
public class PersonalImageController {
    private final PersonalAccess access;
    private final ImageQueryService images;

    public PersonalImageController(PersonalAccess access,ImageQueryService images) {
        this.access=access;
        this.images=images;
    }

    /** 公共预览只含固定合成例子，和任何上传内容都无关。 */
    @GetMapping("/api/me/image-examples")
    public ResponseEntity<List<SyntheticPosterIndex.Example>> examples(HttpServletRequest request) {
        noQuery(request);
        return response(images.examples(access.current()),false);
    }

    /** 接收单一二进制载荷，不接受 multipart 或压缩内容。 */
    @PutMapping(value="/api/me/images/{id}",consumes={"image/png","image/jpeg"})
    public ResponseEntity<ImageQueryService.View> upload(@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        input(request.getHeader("Content-Encoding")==null && request.getHeader("Content-Disposition")==null);
        try {
            var view=images.put(access.current(),uuid(id),request.getContentType(),request.getContentLengthLong(),request.getInputStream());
            return response(view,"PENDING".equals(view.state()));
        } catch(IOException invalid) { throw badRequest(); }
    }

    /** 按原命令核对，禁止回显原图和服务器内部特征。 */
    @GetMapping("/api/me/images/{id}")
    public ResponseEntity<ImageQueryService.View> read(@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        var view=images.read(access.current(),uuid(id));
        return response(view,"PENDING".equals(view.state()));
    }

    /** 删除先撤引用和内存，再返回终态。 */
    @DeleteMapping("/api/me/images/{id}")
    public ResponseEntity<ImageQueryService.View> remove(@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        return response(images.remove(access.current(),uuid(id)),false);
    }
}
