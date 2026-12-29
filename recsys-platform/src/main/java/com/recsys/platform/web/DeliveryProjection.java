package com.recsys.platform.web;

/** 已按来源、曝光、用户和物品四项核实的旧归因，仅用于恢复兼容读模型。 */
public record DeliveryProjection(String bucket,String scene,long issuedMs) {}
