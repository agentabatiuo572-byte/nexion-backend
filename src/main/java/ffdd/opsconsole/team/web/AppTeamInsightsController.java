package ffdd.opsconsole.team.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.user.application.RobotTeamSettlementService;
import org.springframework.beans.factory.annotation.Autowired;

import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.team.application.AppTeamInsightsService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/app/team/insights")
@RequiredArgsConstructor
public class AppTeamInsightsController {
    private final AppTeamInsightsService service;
    @GetMapping("/leaderboard") public ApiResult<Map<String,Object>> leaderboard(@RequestParam(defaultValue="week") String period,
            @RequestParam(defaultValue="1") long page, @RequestParam(defaultValue="100") long pageSize,
            @RequestParam(required=false) String snapshotAt, @RequestParam(required=false) String snapshotVersion,
            Authentication auth){Long id=userId(auth);return id==null?ApiResult.fail(403,"USER_AUTH_REQUIRED"):service.leaderboard(id,period,page,pageSize,snapshotAt,snapshotVersion);}
    @GetMapping("/commissions") public ApiResult<Map<String,Object>> commissions(
            @RequestParam(defaultValue="1") long page, @RequestParam(defaultValue="20") long pageSize,
            @RequestParam(required=false) String snapshotAt, Authentication auth){Long id=userId(auth);return id==null?ApiResult.fail(403,"USER_AUTH_REQUIRED"):service.commissions(id,page,pageSize,snapshotAt);}
    @GetMapping("/unilevel") public ApiResult<Map<String,Object>> unilevel(@RequestParam(defaultValue="week") String period,
            @RequestParam(defaultValue="1") long page, @RequestParam(defaultValue="20") long pageSize,
            @RequestParam(required=false) String snapshotAt, @RequestParam(defaultValue="all") String filter,
            @RequestParam(defaultValue="1") int schemaVersion, Authentication auth){Long id=userId(auth);return id==null?ApiResult.fail(403,"USER_AUTH_REQUIRED"):service.unilevel(id,period,page,pageSize,snapshotAt,filter,schemaVersion);}
    private RobotTeamSettlementService robotPools;

    @Autowired(required = false)
    void setRobotPools(RobotTeamSettlementService robotPools) {
        this.robotPools = robotPools;
    }

    @GetMapping("/leadership-pool")
    public ApiResult<Map<String,Object>> pool(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) {
            return ApiResult.ok(robotPools.leadership(Long.parseLong(auth.getName())));
        }
        Long id = userId(auth);
        return id == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED") : service.leadershipPool(id);
    }
    private Long userId(Authentication authentication){if(authentication==null||!authentication.isAuthenticated()||authentication.getPrincipal()==null||!(authentication.getDetails() instanceof Map<?,?> details)||!"USER".equals(String.valueOf(details.get("subjectType"))))return null;try{long id=Long.parseLong(String.valueOf(authentication.getPrincipal()));return id>0?id:null;}catch(NumberFormatException ignored){return null;}}
}
