-- 独立派生库中仅向控制台暴露指定发布版本的存在性。部署时另授 USAGE 和函数 EXECUTE。
CREATE SCHEMA vector_status_v1;
REVOKE ALL ON SCHEMA vector_status_v1 FROM PUBLIC;
CREATE FUNCTION vector_status_v1.has_profile(requested_version text, requested_user bigint)
RETURNS boolean LANGUAGE sql STABLE STRICT SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (SELECT 1 FROM training_v1.user_vector_v2 u
                   WHERE u.version = r.version AND u.user_id = requested_user)
    FROM training_v1.vector_release r
    WHERE r.version = requested_version AND r.published_at IS NOT NULL
$$;
REVOKE ALL ON FUNCTION vector_status_v1.has_profile(text,bigint) FROM PUBLIC;
COMMENT ON FUNCTION vector_status_v1.has_profile(text,bigint) IS '发布版本用户画像存在性，未发布或版本不匹配返回空';
