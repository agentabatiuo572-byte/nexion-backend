package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.web.OpsSupportAdminAvatarController;
import ffdd.opsconsole.finance.application.WithdrawalAddressLookupService;
import ffdd.opsconsole.finance.application.WithdrawalAddressLookupService.AddressUsers;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/finance/withdrawals/address-users")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('finance_d2_read')")
public class WithdrawalAddressLookupController {
    private final WithdrawalAddressLookupService service;

    @GetMapping
    @CustomerPhoneView("records.*:userId")
    public ApiResult<AddressUsers> lookup(@RequestParam(required = false) String address,
                                         @RequestParam(required = false) Integer pageNum,
                                         @RequestParam(required = false) Integer pageSize) {
        return ApiResult.ok(service.lookup(address, pageNum, pageSize));
    }

    @GetMapping("/{userId}/avatar")
    public ResponseEntity<byte[]> avatar(@PathVariable Long userId, @RequestParam String address) {
        return OpsSupportAdminAvatarController.image(service.avatar(userId, address));
    }
}
