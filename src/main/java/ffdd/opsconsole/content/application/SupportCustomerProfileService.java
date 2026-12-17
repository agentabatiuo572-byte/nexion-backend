package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.ConversationCustomerProfile;
import ffdd.opsconsole.content.domain.CustomerProfileRepository;
import ffdd.opsconsole.content.mapper.SupportCustomerProfileMapper;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.content.mapper.SupportUnboundReceiptMapper;
import ffdd.opsconsole.device.application.OpsDeviceService;
import ffdd.opsconsole.device.facade.SupportDeviceReadFacade;
import ffdd.opsconsole.finance.application.FinanceSupportReadService;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade;
import ffdd.opsconsole.platform.application.PlatformExperienceConfigService;
import ffdd.opsconsole.risk.application.OpsRiskService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.OpsUserService;
import ffdd.opsconsole.user.domain.UserInviterView;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;

/** One service profile for conversations/workbench/360. Unknown never becomes a guessed fact. */
@ApplicationService
@RequiredArgsConstructor(onConstructor_=@org.springframework.beans.factory.annotation.Autowired)
public class SupportCustomerProfileService {
    private static final String DEVICE_SUBJECT_NOT_READY = "SUPPORT_ANALYTICS_CACHE_SUBJECT_NOT_READY";
    private static final Set<String> DEVICE_CACHE_FAILURES = Set.of(DEVICE_SUBJECT_NOT_READY,
        "SUPPORT_ANALYTICS_CACHE_NOT_READY", "SUPPORT_ANALYTICS_CACHE_INVALID", "SUPPORT_ANALYTICS_CACHE_UNAVAILABLE");

    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.user.application.RobotSupportReadService robotReads;
    private final SupportOwnershipService ownership;
    private final SupportBindingMapper bindings;
    private final SupportCustomerProfileMapper mapper;
    private final OpsUserService users;
    private final FinanceSupportReadService finance;
    private final OpsDeviceService devices;
    private final OpsRiskService risk;
    private final CustomerProfileRepository annotations;
    private final SupportMaintenanceService maintenance;
    private final ffdd.opsconsole.content.mapper.SupportWorkbenchMapper workbench;
    private final ffdd.opsconsole.shared.storage.ObjectStorageService storage;
    private final SupportFundsReadFacade funds;
    private final SupportDeviceReadFacade currentDevices;
    private final SupportAnalyticsService analytics;
    private final SupportUnboundReceiptMapper customerLanguages;
    private final PlatformExperienceConfigService experience;
    public SupportCustomerProfileService(SupportOwnershipService ownership,SupportBindingMapper bindings,SupportCustomerProfileMapper mapper,
            OpsUserService users,FinanceSupportReadService finance,OpsDeviceService devices,OpsRiskService risk,CustomerProfileRepository annotations,
            SupportMaintenanceService maintenance,ffdd.opsconsole.content.mapper.SupportWorkbenchMapper workbench,ffdd.opsconsole.shared.storage.ObjectStorageService storage) {
        this(ownership,bindings,mapper,users,finance,devices,risk,annotations,maintenance,workbench,storage,null,null,null,null,null);
    }
    public SupportCustomerProfileService(SupportOwnershipService ownership,SupportBindingMapper bindings,SupportCustomerProfileMapper mapper,
            OpsUserService users,FinanceSupportReadService finance,OpsDeviceService devices,OpsRiskService risk,CustomerProfileRepository annotations,
            SupportMaintenanceService maintenance,ffdd.opsconsole.content.mapper.SupportWorkbenchMapper workbench,ffdd.opsconsole.shared.storage.ObjectStorageService storage,
            SupportFundsReadFacade funds,SupportDeviceReadFacade currentDevices) {
        this(ownership,bindings,mapper,users,finance,devices,risk,annotations,maintenance,workbench,storage,funds,currentDevices,null,null,null);
    }
    public SupportCustomerProfileService(SupportOwnershipService ownership,SupportBindingMapper bindings,SupportCustomerProfileMapper mapper,
            OpsUserService users,FinanceSupportReadService finance,OpsDeviceService devices,OpsRiskService risk,CustomerProfileRepository annotations,
            SupportMaintenanceService maintenance,ffdd.opsconsole.content.mapper.SupportWorkbenchMapper workbench,ffdd.opsconsole.shared.storage.ObjectStorageService storage,
            SupportFundsReadFacade funds,SupportDeviceReadFacade currentDevices,SupportAnalyticsService analytics) {
        this(ownership,bindings,mapper,users,finance,devices,risk,annotations,maintenance,workbench,storage,funds,currentDevices,analytics,null,null);
    }

    String effectiveLanguage(Long customer) {
        return SupportSystemMessage.effectiveLanguageTag(customerLanguages.userLanguage(customer),experience::interfaceLanguages);
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> profile(Long customer) {
        var scope=ownership.customerQueryScope(customer);
        String evaluatedAt=Instant.now().toString();
        var result=new LinkedHashMap<String,Object>();
        result.put("statistics",group(()->analytics==null?null:analytics.statisticsForCustomer(customer,scope)));
        var identity=group(()-> {
            var response=users.profile(customer);
            if(response.getCode()!=0) throw new BizException(response.getCode(),"SUPPORT_IDENTITY_UNAVAILABLE");
            var user=response.getData();if(user==null)return null;
            var data=new LinkedHashMap<String,Object>();data.put("customerId",user.id());data.put("userNo",user.userNo());
            data.put("nickname",user.nickname());String avatar=mapper.avatar(customer);
            data.put("avatar",ffdd.opsconsole.content.domain.SupportCustomerAvatar.ref(customer,avatar));
            data.put("level",first(user.vRank(),user.userLevel()));
            // B73-BE-07: legacy level keeps its first-non-blank value; the two sources stay separate.
            data.put("vRank",blank(user.vRank()));data.put("userLevel",blank(user.userLevel()));
            data.put("inviter",inviter(customer,scope.actorId()));
            data.put("phoneMasked",user.phoneMasked());data.put("region",user.countryCode());data.put("registeredAt",businessUtc(user.registeredAt()));
            data.put("lastLoginAt",businessUtc(user.lastLoginAt()));data.put("accountStatus",user.status());return data;
        });
        result.put("identity",identity);result.put("finance",group(()-> {
            var legacy=group(()->finance.displayTotals(customer));
            var data=new LinkedHashMap<String,Object>();
            if(legacy.get("data") instanceof Map<?,?> totals)totals.forEach((key,value)->data.put((String)key,value));
            else data.put("byCurrency",List.of());
            addNet(data,customer,(String)legacy.get("status"));
            data.put("recentFlows",group(()->finance.flows(customer,1,20,null,null,null,null)));return data;
        }));
        result.put("devices",devices(customer,1,20));
        result.put("risk",group(()-> {
            if(!"READY".equals(identity.get("status")))return null;
            @SuppressWarnings("unchecked") var identityData=(Map<String,Object>)identity.get("data");
            var current=risk.currentScoreUser(String.valueOf(identityData.get("userNo")));
            if(current.getCode()==503 && "K4_RISK_SCORE_UNAVAILABLE".equals(current.getMessage()))return null;
            if(current.getCode()!=0)throw new BizException(current.getCode(),"SUPPORT_RISK_UNAVAILABLE");
            var score=current.getData();if(score==null || score.bandLabel()==null || score.bandLabel().isBlank())return null;
            var data=new LinkedHashMap<String,Object>();data.put("level",score.bandLabel());data.put("serviceExplanation",null);
            data.put("evaluatedAt",score.asOf());data.put("source","CURRENT_RISK_PROJECTION");
            data.put("fieldStatuses",Map.of("serviceExplanation","UNKNOWN"));return data;
        }));
        result.put("annotations",group(()-> {
            var data=new LinkedHashMap<String,Object>();var tags=new ArrayList<String>();
            var customerIdentity=data(result,"identity");var customerRisk=data(result,"risk");
            if(customerIdentity.get("level")!=null) tags.add(customerIdentity.get("level").toString());
            if(customerRisk.get("level")!=null) tags.add(customerRisk.get("level").toString());
            String state=text(customerIdentity,"accountStatus");
            if(state!=null)switch(state.toUpperCase(Locale.ROOT)){case "ACTIVE"->tags.add("账户正常");case "RESTRICTED"->tags.add("账户受限");case "FROZEN"->tags.add("账户冻结");case "BANNED"->tags.add("账户停用");default->{}}
            data.put("systemTags",tags);
            data.put("customTags",annotations.findCustomTags(customer));data.put("notes",annotations.findNotes(customer));return data;
        }));
        result.put("service",group(()-> {
            var data=new LinkedHashMap<>(mapper.service(customer));var assignment=bindings.current(customer);
            for(String field:List.of("lastServiceAt","conversationNo","conversationStatus","archived"))data.putIfAbsent(field,null);
            data.put("assignment",assignment);data.put("assignmentState",assignment==null?"UNBOUND":"BOUND");
            if(assignment!=null && (ownership.supervisor(scope.actorId()) || bindings.eligibleAgent(scope.actorId())==1))
                data.put("assignmentSource",assignment.source());
            var rules=bindings.rules();var coverage=mapper.coverage();
            data.put("activityStatus","UNKNOWN");data.put("lastEffectiveAt",null);data.put("nextMaintenanceAt",null);
            if(assignment!=null && coverage!=null) {
                var q=SupportWorkbenchService.query(scope,customer,rules,coverage);
                q.put("filter","ALL");q.put("keyword",null);q.put("offset",0);q.put("limit",1);
                var rows=workbench.customers(q);
                if(rows.size()!=1)throw new IllegalStateException("SUPPORT_CUSTOMER_PROJECTION_MISSING");
                data.putAll(SupportWorkbenchService.customerView(rows.get(0),rules));
                data.put("nextMaintenanceAt",data.get("nextDueAt"));
                data.put("maintenanceEnabled",data.get("enabled"));
                data.put("evaluatedAt",coverage.observedThroughAt());
            } else data.put("maintenanceEnabled",null);
            return data;
        }));
        result.put("security",unavailable("FORBIDDEN"));result.put("riskCases",unavailable("FORBIDDEN"));
        result.values().forEach(value->{if(value instanceof Map<?,?> section && section.containsKey("status")) {
            @SuppressWarnings("unchecked") var mutable=(Map<String,Object>)section;mutable.put("evaluatedAt",evaluatedAt);
        }});
        var financeData=data(result,"finance");
        if(!financeData.isEmpty()) {
            financeData.put("evaluatedAt",evaluatedAt);
            @SuppressWarnings("unchecked") var recent=(Map<String,Object>)financeData.get("recentFlows");recent.put("evaluatedAt",evaluatedAt);
        }
        result.put("evaluatedAt",evaluatedAt);result.put("actions",actions());return SupportWorkbenchService.wire(result);
    }

    /** Customer scope was authorized before this same-RR read; legacy fund fields keep their own statuses. */
    @SuppressWarnings("unchecked") private void addNet(Map<String,Object> data,long customer,String legacyStatus) {
        SupportFundsReadFacade.NetCustomer net=null;
        if(funds!=null)try {
            var snapshot=analytics==null?funds.readNetContributions(List.of(customer)):analytics.cachedNetForCustomer(customer);
            if(snapshot!=null && snapshot.customers().size()==1 && snapshot.customers().get(0).customerId()==customer
                && snapshot.origins().stream().allMatch(o->o.customerId()==customer) && snapshot.changes().stream().allMatch(c->c.originCustomerId()==customer)) {
                var row=snapshot.customers().get(0);
                if(row.state()==SupportFundsReadFacade.EvidenceState.READY && row.reasons().isEmpty() && row.usdt()!=null && row.nex()!=null)net=row;
            }
        }catch(org.springframework.dao.DataAccessException | IllegalArgumentException | IllegalStateException ex) {
            org.slf4j.LoggerFactory.getLogger(SupportCustomerProfileService.class).warn("Customer net contribution unavailable: {}",ex.getClass().getSimpleName());
        }catch(BizException ex) {
            if(ex.getCode()!=503)throw ex;
            org.slf4j.LoggerFactory.getLogger(SupportCustomerProfileService.class).warn("Customer cached net contribution unavailable");
        }
        if(!(data.get("byCurrency") instanceof List<?> raw))throw new IllegalStateException("SUPPORT_FINANCE_CURRENCIES_UNAVAILABLE");
        var currencies=new LinkedHashMap<String,Map<String,Object>>();
        for(var item:raw) {
            if(!(item instanceof Map<?,?> source) || !(source.get("currency") instanceof String currency) || currencies.containsKey(currency))throw new IllegalStateException("SUPPORT_FINANCE_CURRENCY_INVALID");
            currencies.put(currency,new LinkedHashMap<>((Map<String,Object>)source));
        }
        for(String currency:List.of("USDT","UVT")) {
            var row=currencies.computeIfAbsent(currency,key->{var missing=new LinkedHashMap<String,Object>();missing.put("currency",key);var states=new LinkedHashMap<String,String>();
                for(String field:List.of("creditedDepositTotal","depositRefundTotal","successfulWithdrawalPrincipalTotal","successfulWithdrawalFeeTotal","successfulWithdrawalNetTotal","processingWithdrawalPrincipalTotal","balance","availableBalance")){missing.put(field,null);states.put(field,"READY".equals(legacyStatus)?"UNKNOWN":legacyStatus);}
                missing.put("fieldStatuses",states);return missing;});
            var states=new LinkedHashMap<String,Object>();if(row.get("fieldStatuses") instanceof Map<?,?> old)old.forEach((key,value)->states.put(String.valueOf(key),value));
            row.put("netContributionTotal",net==null?null:FinanceSupportReadService.decimal("USDT".equals(currency)?net.usdt():net.nex()));
            states.put("netContributionTotal",net==null?"UNKNOWN":"READY");row.put("fieldStatuses",states);
        }
        data.put("byCurrency",List.copyOf(currencies.values()));
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> devices(Long customer,long page,int size) {
        SupportWorkbenchService.requireSafeId(customer);SupportWorkbenchService.validatePage(page,size);
        if (ownership.authorizeRobotIfPresent(customer)) return group(() -> robotReads.devices(customer, page, size));
        ownership.requireRead(customer);
        return group(()-> {
            var response=devices.userDevicePage(customer,page,size);
            if(response.getCode()!=0)throw new BizException(response.getCode(),"SUPPORT_DEVICES_UNAVAILABLE");
            var rows=response.getData();if(rows==null)return null;
            var data=new LinkedHashMap<String,Object>();data.put("records",rows.getRecords().stream().map(row->{
                var record=new LinkedHashMap<String,Object>();record.put("id",row.id());record.put("userId",row.userId());record.put("instanceNo",row.instanceNo());
                record.put("sourceChannel",row.sourceChannel());
                record.put("name",row.name());record.put("status",row.status());record.put("runtimeStatus",row.runtimeStatus());record.put("datacenter",row.dcLocation());
                record.put("hashrate",null);record.put("hashrateUnit",null);record.put("storedHashrate",FinanceSupportReadService.decimal(row.hashrate()));
                record.put("dailyUsdt",null);record.put("dailyNex",null);record.put("estimatedDailyUsdt",FinanceSupportReadService.decimal(row.dailyUsdt()));record.put("estimatedDailyNex",FinanceSupportReadService.decimal(row.dailyNex()));
                record.put("hashrateSource","DEVICE_RECORD_MIXED_UNITS");record.put("earningsSource","DEVICE_CONFIGURATION");
                record.put("fieldStatuses",Map.of("hashrate","UNKNOWN","dailyUsdt","UNKNOWN","dailyNex","UNKNOWN"));
                record.put("lastSeenAt",businessUtc(row.lastSeenAt()));record.put("purchasedAt",businessUtc(row.purchasedAt()));
                record.put("activatedAt",businessUtc(row.activatedAt()));record.put("heartbeatAt",businessUtc(row.heartbeatAt()));return record;
            }).toList());data.put("total",rows.getTotal());
            boolean empty=rows.getTotal()==0;
            data.put("pageNum",page);data.put("pageSize",size);data.put("hashrateTotal",empty?"0":null);
            var statuses=new LinkedHashMap<String,String>();statuses.put("hashrateTotal",empty?"READY":"UNKNOWN");
            addCurrentDeviceCounts(data,statuses,customer);data.put("fieldStatuses",statuses);return data;
        });
    }

    private SupportDeviceReadFacade.Snapshot currentDeviceSnapshot(long customer) {
        if (analytics != null) {
            try {
                return analytics.cachedDevicesForCustomer(customer);
            } catch (BizException ex) {
                if (ex.getCode() != 503 || !DEVICE_SUBJECT_NOT_READY.equals(ex.getMessage())) throw ex;
                // A completed generation also omits sandbox users, even when the caller can read their history.
                if (bindings.canonicalCustomer(customer) != 1) throw ex;
            }
        }
        return currentDevices.readCurrent(List.of(customer));
    }

    /** History pagination is independent of the current, proven production holding count. */
    private void addCurrentDeviceCounts(Map<String,Object> data,Map<String,String> statuses,long customer) {
        data.put("heldCount",null);data.put("observedHeldCount",null);data.put("unknownHoldingCount",null);statuses.put("heldCount","UNKNOWN");
        data.put("onlineCount",null);data.put("observedOnlineCount",null);data.put("telemetryUnknownCount",null);statuses.put("onlineCount","UNKNOWN");
        if(currentDevices==null)return;
        try {
            var snapshot=currentDeviceSnapshot(customer);
            summarizeDevices(data,statuses,customer,snapshot);
        }catch(org.springframework.dao.DataAccessException | IllegalArgumentException | IllegalStateException ex) {
            statuses.put("heldCount","ERROR");statuses.put("onlineCount","ERROR");
            org.slf4j.LoggerFactory.getLogger(SupportCustomerProfileService.class).warn("Customer current devices unavailable: {}",ex.getClass().getSimpleName());
        }catch(BizException ex) {
            if(ex.getCode()!=503)throw ex;
            statuses.put("heldCount","ERROR");statuses.put("onlineCount","ERROR");
            String reason=ex.getMessage();
            org.slf4j.LoggerFactory.getLogger(SupportCustomerProfileService.class).warn("Customer cached devices unavailable reason={}",
                reason!=null && DEVICE_CACHE_FAILURES.contains(reason)?reason:"OTHER");
        }
    }

    Map<Long,Map<String,Object>> listDeviceCounts(List<Long> customers) {
        if (customers.isEmpty()) return Map.of();
        var ids = Set.copyOf(customers);
        var stock = analytics == null ? currentDevices.readCurrent(ids) : analytics.cachedPageDevices(ids);
        return deviceCounts(stock, ids);
    }

    static Map<Long,Map<String,Object>> deviceCounts(SupportDeviceReadFacade.Snapshot stock, Set<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        if (stock == null || stock.evaluatedDbAt() == null)
            throw new BizException(503,"SUPPORT_DEVICE_HOLDING_UNAVAILABLE");
        var held = stock.devices().stream().filter(d -> ids.contains(d.customerId()))
                .collect(java.util.stream.Collectors.groupingBy(SupportDeviceReadFacade.DeviceEvidence::customerId));
        var unknown = stock.unknownHoldingDevices().stream().filter(d -> ids.contains(d.customerId()))
                .collect(java.util.stream.Collectors.groupingBy(SupportDeviceReadFacade.DeviceEvidence::customerId));
        var counts = new HashMap<Long,Map<String,Object>>();
        for (long id : ids) {
            var row = new LinkedHashMap<String,Object>();
            var statuses = new LinkedHashMap<String,String>();
            var page = new SupportDeviceReadFacade.Snapshot(held.getOrDefault(id,List.of()),
                    unknown.getOrDefault(id,List.of()),stock.evaluatedDbAt());
            summarizeDevices(row,statuses,id,page);
            row.put("fieldStatuses",statuses);
            counts.put(id,row);
        }
        return counts;
    }

    private static void summarizeDevices(Map<String,Object> data, Map<String,String> statuses, long customer,
                                         SupportDeviceReadFacade.Snapshot snapshot) {
        if(snapshot==null || snapshot.evaluatedDbAt()==null)throw new IllegalStateException("SUPPORT_DEVICE_HOLDING_UNAVAILABLE");
        var seen=new HashSet<Long>();long held=0,unknown=0,online=0,telemetryUnknown=0;
        for(var device:snapshot.devices()) {
            if(device==null || device.customerId()!=customer || device.connectionStatus()==null || !seen.add(device.deviceId()))throw new IllegalStateException("SUPPORT_DEVICE_HOLDING_SCOPE_INVALID");
            int production=SupportAnalyticsService.productionDevice(device);
            if(production==1) {
                held++;
                switch(device.connectionStatus()) {
                    case ONLINE -> online++;
                    case UNKNOWN -> telemetryUnknown++;
                    case OFFLINE, NOT_APPLICABLE -> { }
                }
            }else if(production==0)unknown++;
        }
        for(var device:snapshot.unknownHoldingDevices()) {
            if(device==null || device.customerId()!=customer || !seen.add(device.deviceId()))throw new IllegalStateException("SUPPORT_DEVICE_HOLDING_SCOPE_INVALID");
            if(SupportAnalyticsService.productionDevice(device)>=0)unknown++;
        }
        data.put("observedHeldCount",held);data.put("unknownHoldingCount",unknown);
        data.put("heldCount",unknown==0?held:null);statuses.put("heldCount",unknown==0?"READY":"UNKNOWN");
        long uncertainOnline=unknown+telemetryUnknown;
        data.put("observedOnlineCount",online);data.put("telemetryUnknownCount",uncertainOnline);
        data.put("onlineCount",uncertainOnline==0?online:null);statuses.put("onlineCount",uncertainOnline==0?"READY":"UNKNOWN");
    }

    Map<Long, Map<String, Object>> listFunds(List<Long> customers) {
        return finance.listFunds(customers);
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> fundSummary(Long customer) {
        SupportWorkbenchService.requireSafeId(customer);
        if (ownership.authorizeRobotIfPresent(customer)) return robotReads.fundSummary(customer);
        ownership.requireRead(customer);
        return finance.fundSummary(customer);
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> flows(Long customer,long page,int size,String currency,String status,String from,String to) {
        return flows(customer, page, size, currency, status, from, to, null, null);
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> flows(Long customer,long page,int size,String currency,String status,String from,String to,
            String kind, String group) {
        SupportWorkbenchService.requireSafeId(customer);
        boolean robot = ownership.authorizeRobotIfPresent(customer);
        if (!robot) ownership.requireRead(customer);
        return readFlows(customer, page, size, currency, status, from, to, kind, group, robot);
    }

    /** Shared B153/B159 selector, after the caller authorizes the same customer in its transaction. */
    public Map<String,Object> flowsForAuthorizedCustomer(Long customer,long page,int size,String currency,String status,
            String from,String to,String kind,String group) {
        return readFlows(customer, page, size, currency, status, from, to, kind, group, false);
    }

    private Map<String,Object> readFlows(Long customer, long page, int size, String currency, String status,
            String from, String to, String kind, String group, boolean robot) {
        SupportWorkbenchService.validatePage(page,size);
        if (kind != null && !Set.of("DEPOSIT", "WITHDRAWAL").contains(kind)
                || group != null && !Set.of("CREDITED", "SUCCEEDED", "UNFINISHED").contains(group)) {
            throw new BizException(422, "SUPPORT_FLOW_FILTER_INVALID");
        }
        String groupKind = group == null ? kind : "CREDITED".equals(group) ? "DEPOSIT" : "WITHDRAWAL";
        if (kind != null && !kind.equals(groupKind)) throw new BizException(422, "SUPPORT_FLOW_FILTER_INVALID");
        if(currency!=null && !currency.matches("[A-Z][A-Z0-9]{0,15}") || status!=null && !status.matches("[A-Z][A-Z0-9_]{0,63}"))
            throw new BizException(422,"SUPPORT_FLOW_FILTER_INVALID");
        LocalDateTime start=parseTime(from),end=parseTime(to);
        if(start!=null && end!=null && !start.isBefore(end))throw new BizException(422,"SUPPORT_FLOW_RANGE_INVALID");
        return SupportWorkbenchService.wire(group(() -> robot
                ? robotReads.flows(customer, page, size, currency, status, start, end, groupKind, group)
                : finance.flows(customer, page, size, currency, status, start, end, groupKind, group)));
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ConversationCustomerProfile conversationProfile(Long customer) {
        var groups=profile(customer);var identity=data(groups,"identity");var risk=data(groups,"risk");var annotations=data(groups,"annotations");
        var finance=data(groups,"finance");var devices=data(groups,"devices");var service=data(groups,"service");
        @SuppressWarnings("unchecked") List<Map<String,Object>> currencies=(List<Map<String,Object>>)finance.getOrDefault("byCurrency",List.of());
        var usdt=currencies.stream().filter(row->"USDT".equals(row.get("currency"))).findFirst().orElse(Map.of());
        @SuppressWarnings("unchecked") List<ConversationCustomerProfile.CustomerNote> notes=(List<ConversationCustomerProfile.CustomerNote>)annotations.getOrDefault("notes",List.of());
        return new ConversationCustomerProfile(text(identity,"userNo"),text(identity,"nickname"),text(identity,"phoneMasked"),text(identity,"level"),
            strings(annotations.get("systemTags")),strings(annotations.get("customTags")),text(risk,"level"),text(risk,"serviceExplanation"),
            amount(usdt,"creditedDepositTotal"),amount(usdt,"successfulWithdrawalPrincipalTotal"),amount(usdt,"availableBalance"),
            service.get("ticketCount") instanceof Number n?n.intValue():null,devices.get("heldCount")==null?null:String.valueOf(devices.get("heldCount")),
            null,null,text(identity,"region"),text(identity,"registeredAt"),text(identity,"lastLoginAt"),legacyLedger(finance),notes,groups);
    }
    private static Map<String,Object> actions() {
        var result=new LinkedHashMap<String,Object>();
        Map.of("resetPassword","user_c5_password_reset","freeze","user_c2_account_freeze","unfreeze","user_c2_account_unfreeze",
            "adjustBalance","user_c3_adjust_create").forEach((name,permission)->result.put(name,Map.of("allowed",SupportOwnershipService.hasAuthority(permission),
                "reason",SupportOwnershipService.hasAuthority(permission)?"":"PERMISSION_REQUIRED","permission",permission)));
        return result;
    }
    public static Map<String,Object> group(Supplier<?> read) {
        try {Object data=read.get();if(data==null)return unavailable("UNKNOWN");var result=new LinkedHashMap<String,Object>();
            result.put("status","READY");result.put("data",data);result.put("evaluatedAt",Instant.now().toString());return result;
        } catch(RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(SupportCustomerProfileService.class).warn("Service profile section unavailable: {}",ex.getClass().getSimpleName());
            return unavailable(ex instanceof BizException b && b.getCode()==403?"FORBIDDEN":"ERROR");
        }
    }
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public SupportAttachmentService.Content avatar(Long customer) {
        ownership.requireRead(customer);
        return SupportAttachmentService.readCustomerAvatar(storage, customer, mapper.avatar(customer));
    }
    private static String businessUtc(LocalDateTime at){return at==null?null:at.atZone(ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE).toInstant().toString();}
    @SuppressWarnings("unchecked") private static List<ConversationCustomerProfile.LedgerEntry> legacyLedger(Map<String,Object> finance) {
        var recent=finance.get("recentFlows");if(!(recent instanceof Map<?,?> section) || !(section.get("data") instanceof Map<?,?> data) || !(data.get("records") instanceof List<?> rows))return List.of();
        return rows.stream().map(value->{var row=(Map<String,Object>)value;String amount=row.get("principal")==null?null:row.get("principal")+" "+row.get("currency");
            return new ConversationCustomerProfile.LedgerEntry(text(row,"kind"),text(row,"createdAt"),amount,"DEPOSIT".equals(row.get("kind")),Set.of("SUBMITTED","PENDING","REVIEW_PENDING","PROCESSING").contains(text(row,"status")));}).toList();
    }
    private Map<String,Object> inviter(long customer,long actor) {
        UserInviterView view;
        try {view=users.inviters(List.of(customer)).get(customer);}
        catch(RuntimeException ex){view=null;}
        if(view==null)view=UserInviterView.unknown(UserInviterView.Reason.SOURCE_READ_FAILED);
        Long target=null;
        if(view.state()==UserInviterView.State.PRESENT && view.userNo()!=null) {
            try {target=users.userIdByUserNo(view.userNo());}
            catch(RuntimeException ex){target=null;}
        }
        boolean navigable=false;
        if(target!=null) {
            try {navigable=ownership.canRead(actor,target);}
            catch(RuntimeException ex){navigable=false;}
        }
        var data=new LinkedHashMap<String,Object>();
        data.put("state",view.state().name());data.put("userNo",view.userNo());data.put("nickname",view.nickname());
        data.put("reason",view.reason()==null?null:view.reason().name());data.put("navigable",navigable);
        data.put("customerId",navigable?String.valueOf(target):null);return data;
    }
    private static Map<String,Object> unavailable(String status) {var result=new LinkedHashMap<String,Object>();result.put("status",status);result.put("data",null);result.put("evaluatedAt",Instant.now().toString());if("ERROR".equals(status))result.put("errorHint","Please retry this section");return result;}
    @SuppressWarnings("unchecked") private static Map<String,Object> data(Map<String,Object> groups,String key){var group=(Map<String,Object>)groups.get(key);return group!=null && group.get("data") instanceof Map<?,?> data?(Map<String,Object>)data:Map.of();}
    private static String text(Map<String,Object> data,String key){return data.get(key)==null?null:data.get(key).toString();}
    private static String amount(Map<String,Object> data,String key){return data.get(key)==null?null:data.get(key)+" USDT";}
    private static String first(String a,String b){return a!=null && !a.isBlank()?a:b!=null && !b.isBlank()?b:null;}
    private static String blank(String value){return value==null || value.isBlank()?null:value;}
    @SuppressWarnings("unchecked") private static List<String> strings(Object value){return value instanceof List<?>?(List<String>)value:List.of();}
    private static LocalDateTime parseTime(String value){if(value==null)return null;try{return LocalDateTime.ofInstant(Instant.parse(value),ZoneOffset.UTC);}catch(DateTimeException ex){throw new BizException(422,"SUPPORT_FLOW_RANGE_INVALID");}}
}
