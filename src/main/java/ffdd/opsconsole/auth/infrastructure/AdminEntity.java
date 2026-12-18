package ffdd.opsconsole.auth.infrastructure;

import com.baomidou.mybatisplus.annotation.TableName;
import ffdd.opsconsole.shared.domain.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("nx_admin")
public class AdminEntity extends BaseEntity {
    private String username;
    @com.baomidou.mybatisplus.annotation.TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.time.LocalDateTime usernameSince;
    private String passwordHash;
    private String nickname;
    @com.baomidou.mybatisplus.annotation.TableField(value = "`alias`", updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String alias;
    private String email;
    private String phone;
    private Integer superAdmin;
    private Integer status;
    private Long version;
}
