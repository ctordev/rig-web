package org.rigweb.kiosk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Deploy-guard gate for the kiosk TLS wiring (batch A3, plan
 * 2026-12-25 §6/§7): the manifest must attach the network security
 * config, the config must keep cleartext permitted (the dev emulator
 * and the pre-TLS rig are http) and must pin the rig CA from res/raw —
 * the frozen mechanism, no src="user" and no weaker trust model — and
 * the placeholder flow must keep a fresh clone building without the
 * real CA (R1-R5, android/rig-web-kiosk/docs/API.md). Since the relay plan 2026-12-27
 * section 8.3 the config pins a SECOND anchor, the hub CA, through the
 * exact same placeholder flow. Repo files are located relative to the
 * app module dir, the unit tests' working dir (the ScriptDeployerTest
 * pattern).
 */
public class NetworkSecurityConfigTest {

    private static final String MANIFEST = "src/main/AndroidManifest.xml";
    private static final String NSC =
            "src/main/res/xml/network_security_config.xml";
    private static final String BUILD_SH = "../../build.sh";
    private static final String GITIGNORE = "../../.gitignore";
    /** The placeholder template lives INSIDE the module mount (the build
     *  container mounts the whole android/ tree), next to
     *  setup-emulator.sh. */
    private static final String PLACEHOLDER = "../tools/rigweb-ca-placeholder.pem";
    /** The gitignored real-CA slot every part of the flow agrees on. */
    private static final String CA_SLOT =
            "rig-web-kiosk/app/src/main/res/raw/rigweb_ca.pem";
    /** The hub CA placeholder (plan 2026-12-27 "rig-web relay via the
     *  public hub" section 8.3): the second trust anchor follows the
     *  exact same placeholder flow as the rig CA above. */
    private static final String HUB_PLACEHOLDER = "../tools/rigweb-hub-ca-placeholder.pem";
    /** The gitignored hub-CA slot the second anchor agrees on. */
    private static final String HUB_CA_SLOT =
            "rig-web-kiosk/app/src/main/res/raw/rigweb_hub_ca.pem";

    // ---------------------------------------------------------------- utils

    private static String read(String path) throws Exception {
        File f = new File(path);
        assertTrue("repo file not found: " + f.getPath()
                + " (the test working dir must be the app module)", f.isFile());
        StringBuilder sb = new StringBuilder();
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
        try {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } finally {
            r.close();
        }
        return sb.toString();
    }

    private static Document xml(String path) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        DocumentBuilder b = f.newDocumentBuilder();
        return b.parse(new File(path));   // well-formedness gate
    }

    // ---------------------------------------------------------------- tests

    @Test
    public void manifestAttachesTheNetworkSecurityConfig() throws Exception {
        String manifest = read(MANIFEST);
        assertTrue("the manifest must attach android:networkSecurityConfig"
                        + "=\"@xml/network_security_config\"",
                manifest.contains(
                        "android:networkSecurityConfig=\"@xml/network_security_config\""));
        // the attribute stays for API < 24 (SM-T210), where the config
        // file does not exist for the platform
        assertTrue("keep android:usesCleartextTraffic=\"true\" for API < 24",
                manifest.contains("android:usesCleartextTraffic=\"true\""));
        // the referenced config file exists
        assertTrue(NSC + " must exist", new File(NSC).isFile());
        xml(NSC);   // well-formed
        xml(MANIFEST);   // well-formed
    }

    @Test
    public void nscKeepsCleartextPermitted() throws Exception {
        String nsc = read(NSC);
        // the dev emulator (http://10.0.2.2:8090) and the pre-TLS rig
        // keep working: base-config must not lock cleartext down
        assertTrue("base-config must keep cleartextTrafficPermitted=\"true\"",
                nsc.contains("<base-config cleartextTrafficPermitted=\"true\""));
    }

    @Test
    public void nscPinsTheRigCaFromRaw() throws Exception {
        String nsc = read(NSC);
        Document d = xml(NSC);
        Element root = d.getDocumentElement();
        assertEquals("network-security-config", root.getTagName());
        // the frozen mechanism: a domain-config for the rig domain with
        // the CA pinned from res/raw
        NodeList configs = root.getElementsByTagName("domain-config");
        assertTrue("the rig domain-config must exist", configs.getLength() > 0);
        NodeList domains = ((Element) configs.item(0)).getElementsByTagName("domain");
        assertTrue("the rig domain-config must declare its domain",
                domains.getLength() > 0);
        // every certificates source is one of the two pinned raw CAs or
        // the platform system anchors: no src="user", no weaker trust
        // model (plan §2.3; the hub anchor added by the relay plan
        // 2026-12-27 section 8.3 stays inside the same whitelist).
        // Both raw anchors sit in BOTH trust-anchor blocks (base-config
        // and the rig domain-config), so https validates for any host
        // the kiosk URL names — the rig and the hub alike (the rig IP
        // and the hub address are personal infrastructure, never
        // committed).
        NodeList certs = root.getElementsByTagName("certificates");
        assertTrue("the config must pin @raw/rigweb_ca",
                nsc.contains("src=\"@raw/rigweb_ca\""));
        assertTrue("the config must pin @raw/rigweb_hub_ca",
                nsc.contains("src=\"@raw/rigweb_hub_ca\""));
        for (int i = 0; i < certs.getLength(); i++) {
            String src = ((Element) certs.item(i)).getAttribute("src");
            assertTrue("forbidden trust anchor src=\"" + src + "\"",
                    "@raw/rigweb_ca".equals(src)
                            || "@raw/rigweb_hub_ca".equals(src)
                            || "system".equals(src));
        }
        // both anchors in both blocks: every trust-anchors element
        // carries the rig CA AND the hub CA (the kiosk talks to the rig
        // and to the hub through the same code)
        NodeList anchors = root.getElementsByTagName("trust-anchors");
        assertTrue("the config must carry trust-anchor blocks",
                anchors.getLength() >= 2);
        for (int i = 0; i < anchors.getLength(); i++) {
            NodeList blockCerts =
                    ((Element) anchors.item(i)).getElementsByTagName(
                            "certificates");
            boolean rig = false;
            boolean hub = false;
            for (int j = 0; j < blockCerts.getLength(); j++) {
                String src = ((Element) blockCerts.item(j))
                        .getAttribute("src");
                rig |= "@raw/rigweb_ca".equals(src);
                hub |= "@raw/rigweb_hub_ca".equals(src);
            }
            assertTrue("trust-anchors block " + i + " must pin the rig CA"
                    + " (found " + rig + ", hub " + hub + ")", rig);
            assertTrue("trust-anchors block " + i + " must pin the hub CA"
                    + " (found " + rig + ", hub " + hub + ")", hub);
        }
    }

    @Test
    public void freshCloneBuildsWithoutTheRealCa() throws Exception {
        // R1/R2: the real CAs are gitignored and never committed; the
        // generated files must not spoil git status either
        String ignore = read(GITIGNORE);
        assertTrue(".gitignore must exclude the real CA slot",
                ignore.contains(CA_SLOT));
        assertTrue(".gitignore must exclude the hub CA slot",
                ignore.contains(HUB_CA_SLOT));
        // R4: build.sh substitutes the committed placeholders with loud
        // warnings whenever the real CAs are missing
        String build = read(BUILD_SH);
        assertTrue("build.sh must carry the ensure_rigweb_ca pre-step",
                build.contains("ensure_rigweb_ca"));
        // the definition plus one call in each gradle target (apk,
        // release, lint, test, gradle)
        int ensures = 0;
        for (int at = build.indexOf("ensure_rigweb_ca"); at >= 0;
                at = build.indexOf("ensure_rigweb_ca", at + 1)) {
            ensures++;
        }
        assertTrue("ensure_rigweb_ca must be defined AND called by every"
                + " gradle target (found " + ensures + " occurrences)",
                ensures >= 6);
        assertTrue("build.sh must substitute the committed placeholder",
                build.contains("rigweb-ca-placeholder.pem"));
        assertTrue("the substitution must warn loudly (R4)",
                build.contains("WARNING: the APK trust anchor is the BUILD PLACEHOLDER"));
        // the hub CA follows the exact same flow (plan 2026-12-27
        // section 8.3): ensure_hubweb_ca defined + called by every
        // gradle target, warning, placeholder template, fetch script
        assertTrue("build.sh must carry the ensure_hubweb_ca pre-step",
                build.contains("ensure_hubweb_ca"));
        int hubEnsures = 0;
        for (int at = build.indexOf("ensure_hubweb_ca"); at >= 0;
                at = build.indexOf("ensure_hubweb_ca", at + 1)) {
            hubEnsures++;
        }
        assertTrue("ensure_hubweb_ca must be defined AND called by every"
                + " gradle target (found " + hubEnsures + " occurrences)",
                hubEnsures >= 6);
        assertTrue("build.sh must substitute the hub placeholder",
                build.contains("rigweb-hub-ca-placeholder.pem"));
        assertTrue("the hub substitution must warn loudly",
                build.contains("WARNING: the hub trust anchor is the BUILD PLACEHOLDER"));
        assertTrue("build.sh must point at rig-web-kiosk/tools/fetch-hub-ca.sh",
                build.contains("rig-web-kiosk/tools/fetch-hub-ca.sh"));
        // R4: a build shipping the placeholder warns EVERY time — the
        // placeholder left by a previous build must not pass silently
        assertTrue("a leftover placeholder must still warn (R4)",
                build.contains("! grep -q \"BUILD PLACEHOLDER\""));
        // R2: the placeholders exist and are unmistakably labelled
        String placeholder = read(PLACEHOLDER);
        assertTrue("the placeholder must label itself",
                placeholder.contains("BUILD PLACEHOLDER"));
        assertTrue("the placeholder must point at fetch-ca.sh",
                placeholder.contains("fetch-ca.sh"));
        assertTrue("the placeholder must be a parseable PEM block",
                placeholder.contains("-----BEGIN CERTIFICATE-----"));
        String hubPlaceholder = read(HUB_PLACEHOLDER);
        assertTrue("the hub placeholder must label itself",
                hubPlaceholder.contains("BUILD PLACEHOLDER"));
        assertTrue("the hub placeholder must point at fetch-hub-ca.sh",
                hubPlaceholder.contains("fetch-hub-ca.sh"));
        assertTrue("the hub placeholder must be a parseable PEM block",
                hubPlaceholder.contains("-----BEGIN CERTIFICATE-----"));
        // R3: fetch-ca.sh / fetch-hub-ca.sh (host-side tools, outside
        // the build container) write the very slots the config pins —
        // build.sh's warnings are the pointers from inside the mount to
        // them
        assertTrue("build.sh must point at rig-web-kiosk/tools/fetch-ca.sh",
                build.contains("rig-web-kiosk/tools/fetch-ca.sh"));
        assertTrue("the placeholder header must name the fetch script",
                placeholder.contains("rig-web-kiosk/tools/fetch-ca.sh"));
        assertTrue("the hub placeholder header must name the fetch script",
                hubPlaceholder.contains("rig-web-kiosk/tools/fetch-hub-ca.sh"));
    }

    @Test
    public void urlStringsMentionHttpsInBothDictionaries() throws Exception {
        // batch A3: the error/hint strings stopped promising «http only»
        for (String dict : new String[]{"src/main/res/values/strings_settings.xml",
                "src/main/res/values-ru/strings_settings.xml"}) {
            String s = read(dict);
            assertTrue(dict + ": settings_url_invalid must mention https",
                    s.contains("name=\"settings_url_invalid\"")
                            && s.contains("https://"));
            // the three URL strings all name both schemes
            for (String key : new String[]{"settings_url_dialog_hint",
                    "settings_url_invalid", "settings_url_hint"}) {
                int at = s.indexOf("name=\"" + key + "\"");
                assertTrue(dict + ": missing " + key, at >= 0);
                int end = s.indexOf("</string>", at);
                assertTrue(dict + ": unterminated " + key, end > at);
                assertTrue(dict + ": " + key + " must mention https",
                        s.substring(at, end).contains("https://"));
            }
            // key parity between the dictionaries (batch A3 keeps both
            // sets equal; the parity is pinned here for the settings set)
            Set<String> en = stringKeys("src/main/res/values/strings_settings.xml");
            Set<String> ru = stringKeys("src/main/res/values-ru/strings_settings.xml");
            assertEquals("settings dictionary key parity", en, ru);
        }
    }

    private static Set<String> stringKeys(String path) throws Exception {
        Document d = xml(path);
        NodeList nodes = d.getElementsByTagName("string");
        Set<String> keys = new LinkedHashSet<String>();
        for (int i = 0; i < nodes.getLength(); i++) {
            Element e = (Element) nodes.item(i);
            keys.add(e.getAttribute("name"));
        }
        return keys;
    }
}
