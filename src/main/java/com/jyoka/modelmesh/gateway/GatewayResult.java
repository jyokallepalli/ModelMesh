package com.jyoka.modelmesh.gateway;

/**
 * @param failovers how many providers were passed over (failed or circuit open)
 *                  before this one answered; 0 means the preferred provider answered
 */
public record GatewayResult(String text, String provider, int attempts, int failovers) {}
