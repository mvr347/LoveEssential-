package dev.lovelace.loveessential.config;

import static org.junit.jupiter.api.Assertions.*;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class ClaimsPlaceholderRenameTest {

  @Test
  void oldIdentifierIsRewrittenInTemplatesAndVariants() throws Exception {
    var y = new YamlConfiguration();
    y.loadFromString(
        "placeholders:\n"
            + "  claims:\n"
            + "    template: 'a %advancedclaims_claims%'\n"
            + "    variants:\n"
            + "      - {template: '%advancedclaims_claims_max%', when: x}\n");

    ModuleConfigs.renameClaimsPlaceholders(y);

    assertEquals("a %loveclaims_claims%", y.getString("placeholders.claims.template"));
    assertEquals(
        "%loveclaims_claims_max%",
        y.getMapList("placeholders.claims.variants").get(0).get("template"));
  }
}
