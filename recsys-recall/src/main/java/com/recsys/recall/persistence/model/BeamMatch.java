package com.recsys.recall.persistence.model;

/** 保留输入序号，使相同前缀的多条生成路径能分别计分。 */
public record BeamMatch(int beam, long itemId) {}
