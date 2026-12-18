package ffdd.opsconsole.finance.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record D1CustomerIdentity(String userNo, String nickname, String avatarRef, String supportAdvisorName,
                                 String supportAdvisorAccount, String supportAdvisorAlias) {}
