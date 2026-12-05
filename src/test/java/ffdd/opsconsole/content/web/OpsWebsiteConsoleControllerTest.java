package ffdd.opsconsole.content.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ffdd.opsconsole.content.application.OpsWebsiteConsoleService;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class OpsWebsiteConsoleControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void savePublishAndRollbackWorkWithVietnamClockAndTextCountries() {
        Map<String, String> store = new LinkedHashMap<>();
        PlatformConfigFacade configFacade = new PlatformConfigFacade() {
            @Override
            public Optional<String> activeValue(String configKey) {
                return Optional.ofNullable(store.get(configKey));
            }

            @Override
            public void upsertAdminValue(String configKey, String configValue, String valueType, String configGroup, String remark) {
                store.put(configKey, configValue);
            }
        };

        OpsWebsiteConsoleService service = new OpsWebsiteConsoleService(configFacade, null, null, null, null);
        OpsWebsiteConsoleController controller = new OpsWebsiteConsoleController(service);

        var initial = controller.overview();
        assertEquals(0, initial.getCode());
        Map<String, Object> initData = initial.getData();
        assertEquals(1, initData.get("version"));
        Map<String, Object> cfg = (Map<String, Object>) initData.get("config");
        Map<String, Object> clock = (Map<String, Object>) cfg.get("clock");
        Map<String, Object> stats = (Map<String, Object>) cfg.get("stats");
        assertEquals("Asia/Ho_Chi_Minh", clock.get("timeZone"));
        assertEquals("10+", stats.get("countries"));

        Map<String, Object> nextCfg = new LinkedHashMap<>(cfg);
        Map<String, Object> nextStats = new LinkedHashMap<>(stats);
        nextStats.put("countries", "15+");
        nextStats.put("nodes", 200);
        nextCfg.put("stats", nextStats);

        var saved = controller.saveAndPublish(new OpsWebsiteConsoleController.SaveRequest(nextCfg, "更新国家数与节点数"));
        assertEquals(0, saved.getCode());
        assertEquals(2, saved.getData().get("version"));

        var pub = controller.publicConfig().getBody();
        assertNotNull(pub);
        Map<String, Object> pubStats = (Map<String, Object>) pub.getData().get("stats");
        assertEquals("15+", pubStats.get("countries"));
        assertEquals(200, pubStats.get("nodes"));

        List<Map<String, Object>> revisions = (List<Map<String, Object>>) saved.getData().get("revisions");
        assertTrue(revisions.size() >= 1);

        var rolled = controller.rollback(new OpsWebsiteConsoleController.RollbackRequest(2, "验证回滚"));
        assertEquals(0, rolled.getCode());
        assertEquals(3, rolled.getData().get("version"));
    }
}
