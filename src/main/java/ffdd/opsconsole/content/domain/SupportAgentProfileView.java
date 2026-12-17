package ffdd.opsconsole.content.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record SupportAgentProfileView(
        String id,
        Long adminId,
        String name,
        String email,
        String adminRole,
        String status,
        String seatType,
        String position,
        List<String> serviceTypes,
        List<String> tags,
        Integer maxConcurrent,
        Boolean enabled,
        Boolean transferable,
        Boolean busy,
        Long assignedUserCount,
        Long version,
        String updatedAt,String avatarAssetId,Long avatarVersion,Boolean assignmentEligible,
        String imTool, String imLink, boolean imEditable,
        @JsonInclude(JsonInclude.Include.NON_NULL) String agentAccount) {
    public SupportAgentProfileView(String id,Long adminId,String name,String email,String adminRole,String status,String seatType,String position,
            List<String> serviceTypes,List<String> tags,Integer maxConcurrent,Boolean enabled,Boolean transferable,Boolean busy,Long assignedUserCount,
            Long version,String updatedAt,String avatarAssetId,Long avatarVersion,Boolean assignmentEligible) {
        this(id,adminId,name,email,adminRole,status,seatType,position,serviceTypes,tags,maxConcurrent,enabled,transferable,busy,
                assignedUserCount,version,updatedAt,avatarAssetId,avatarVersion,assignmentEligible,null,null,false,null);
    }

    public SupportAgentProfileView(String id,Long adminId,String name,String email,String adminRole,String status,String seatType,String position,
            List<String> serviceTypes,List<String> tags,Integer maxConcurrent,Boolean enabled,Boolean transferable,Boolean busy,Long assignedUserCount,Long version,String updatedAt,String avatarAssetId,Long avatarVersion) {
        this(id,adminId,name,email,adminRole,status,seatType,position,serviceTypes,tags,maxConcurrent,enabled,transferable,busy,assignedUserCount,version,updatedAt,avatarAssetId,avatarVersion,null);
    }
    public String getAvatarRef() {
        return avatarAssetId==null || avatarAssetId.isBlank()?null:"/api/admin/content/support-agents/"+adminId+"/avatar";
    }
    public SupportAgentProfileView(String id,Long adminId,String name,String email,String adminRole,String status,String seatType,String position,
            List<String> serviceTypes,List<String> tags,Integer maxConcurrent,Boolean enabled,Boolean transferable,Boolean busy,Long assignedUserCount,Long version,String updatedAt) {
        this(id,adminId,name,email,adminRole,status,seatType,position,serviceTypes,tags,maxConcurrent,enabled,transferable,busy,assignedUserCount,version,updatedAt,null,0L);
    }
    public SupportAgentProfileView(
            String id, Long adminId, String name, String email, String adminRole, String status,
            String seatType, String position, List<String> serviceTypes, List<String> tags,
            Integer maxConcurrent, Boolean enabled, Boolean transferable, Boolean busy,
            Long assignedUserCount, String updatedAt) {
        this(id, adminId, name, email, adminRole, status, seatType, position, serviceTypes, tags,
                maxConcurrent, enabled, transferable, busy, assignedUserCount, 1L, updatedAt);
    }
}
