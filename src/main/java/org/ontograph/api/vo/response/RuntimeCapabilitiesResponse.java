package org.ontograph.api.vo.response;

import java.util.List;

import org.ontograph.cluster.WorkAdmission;

/**
 * 当前启动代次的代码读取能力；不包含连接配置、账号、图名或业务数据。
 */
public record RuntimeCapabilitiesResponse(int format, String instanceId, boolean clustered, String node,
                                          List<String> configuredNodes, WorkAdmission.State state,
                                          List<String> readerCapabilities) {
}
