package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for the {@code mcgit.*} permission node mapping. */
class McGitPermissionsTest {

    @Test
    void everySubcommandMapsToExpectedNode() {
        assertEquals(McGitPermissions.BACKUP, McGitPermissions.requiredNode("backup"));
        assertEquals(McGitPermissions.STATUS, McGitPermissions.requiredNode("status"));
        assertEquals(McGitPermissions.STATUS, McGitPermissions.requiredNode("log"));
        assertEquals(McGitPermissions.STATUS, McGitPermissions.requiredNode("last"));
        assertEquals(McGitPermissions.DIFF, McGitPermissions.requiredNode("diff"));
        assertEquals(McGitPermissions.NETWORK, McGitPermissions.requiredNode("network"));
        assertEquals(McGitPermissions.RELOAD, McGitPermissions.requiredNode("reload"));
        // help/unknown need only the base mcgit.use gate.
        assertNull(McGitPermissions.requiredNode("help"));
        assertNull(McGitPermissions.requiredNode("bogus"));
    }

    @Test
    void nodeNamesAreUniqueAndNamespaced() {
        Set<String> nodes = new HashSet<>(Set.of(
                McGitPermissions.USE, McGitPermissions.ADMIN, McGitPermissions.BACKUP,
                McGitPermissions.STATUS, McGitPermissions.DIFF, McGitPermissions.RELOAD,
                McGitPermissions.UPDATE_NOTIFY));
        assertEquals(7, nodes.size());
        for (String n : nodes) {
            assertTrue(n.startsWith("mcgit."), n);
        }
    }
}
