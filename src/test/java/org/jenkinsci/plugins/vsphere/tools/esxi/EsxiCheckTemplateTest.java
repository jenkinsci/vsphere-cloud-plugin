/*   Copyright 2026, Jim Klimov
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */
package org.jenkinsci.plugins.vsphere.tools.esxi;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.util.FormValidation;
import java.util.List;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.vsphere.EsxiSshBackendConfig;
import org.jenkinsci.plugins.vsphere.VSphereConnectionConfig;
import org.jenkinsci.plugins.vsphere.folder.FolderVSphereCloudProperty;
import org.jenkinsci.plugins.vsphere.vSphereCloud;
import org.jenkinsci.plugins.vsphere.vSphereCloudSlaveTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The Check Template button of a template of a standalone ESXi host checks it over SSH, with the saved connection
 * settings of its cloud.
 */
@WithJenkins
class EsxiCheckTemplateTest {

    private FakeEsxiHost host;
    private FakeEsxiSshServer server;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    /** A host with a master VM, which has a snapshot ("base") if asked for, and the credentials for the host. */
    private void start(boolean withSnapshot) throws Exception {
        host = new FakeEsxiHost();
        final FakeEsxiHost.FakeVm master =
                host.addVm(5, "master", "datastore1", "master/master.vmx", "displayName = \"master\"\n");
        if (withSnapshot) {
            master.snapshots.add(new String[] {"base", "", "false", "false", "1"});
        }
        server = new FakeEsxiSshServer(host, "secret", null, false);
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new UsernamePasswordCredentialsImpl(
                        CredentialsScope.GLOBAL, "esxi-password", "an ESXi host", "root", "secret"));
    }

    private vSphereCloud esxiCloud(String description) {
        final EsxiSshBackendConfig esxi = new EsxiSshBackendConfig("esxi-password");
        esxi.setPort(server.port());
        esxi.setHostKeyPolicy(EsxiHostKeyPolicy.FINGERPRINT);
        esxi.setHostKeyFingerprint(server.hostKeySha256());
        esxi.setConnectTimeoutSeconds(10);
        esxi.setCommandTimeoutSeconds(10);
        final VSphereConnectionConfig config = new VSphereConnectionConfig("127.0.0.1");
        config.setBackend(esxi);
        return new vSphereCloud(config, description, 0, 0, false, List.of());
    }

    private static vSphereCloudSlaveTemplate.DescriptorImpl descriptor(JenkinsRule r) {
        return r.jenkins.getDescriptorByType(vSphereCloudSlaveTemplate.DescriptorImpl.class);
    }

    /**
     * What the button gets from the form of an ESXi cloud: its description, its host, the credentials and fingerprint
     * trust of the ESXi settings, and no certificate setting (which is vCenter's).
     */
    private static FormValidation check(
            JenkinsRule r,
            AbstractFolder<?> folder,
            String description,
            String master,
            boolean useSnapshot,
            String snapshotName,
            String targetHost) {
        return descriptor(r)
                .doTestCloneParameters(
                        folder,
                        description,
                        "127.0.0.1",
                        false,
                        "esxi-password",
                        "FINGERPRINT",
                        master,
                        false,
                        useSnapshot,
                        snapshotName,
                        targetHost,
                        null);
    }

    @Test
    void aTemplateOfASavedEsxiCloudIsCheckedOverSsh(JenkinsRule r) throws Exception {
        start(true);
        r.jenkins.clouds.add(esxiCloud("Lab ESXi"));

        final FormValidation result = check(r, null, "Lab ESXi", "master", true, null, null);

        assertThat(result.renderHtml(), result.kind, is(FormValidation.Kind.OK));
        assertThat(result.getMessage(), is("Success"));
        assertThat(host.ran("/bin/vim-cmd vmsvc/snapshot.get 5"), is(true));
    }

    @Test
    void aMasterThatIsNotOnTheHostIsSaidToBeNotFound(JenkinsRule r) throws Exception {
        start(true);
        r.jenkins.clouds.add(esxiCloud("Lab ESXi"));

        final FormValidation result = check(r, null, "Lab ESXi", "no-such-master", false, null, null);

        assertThat(result.kind, is(FormValidation.Kind.ERROR));
        assertThat(result.getMessage(), containsString("master image"));
        assertThat(result.getMessage(), containsString("not found"));
    }

    @Test
    void aMasterWithoutSnapshotsHasNoneToBeClonedFrom(JenkinsRule r) throws Exception {
        start(false);
        r.jenkins.clouds.add(esxiCloud("Lab ESXi"));

        final FormValidation result = check(r, null, "Lab ESXi", "master", true, null, null);

        assertThat(result.kind, is(FormValidation.Kind.ERROR));
        assertThat(result.getMessage(), is("No snapshots found."));
    }

    @Test
    void aNamedSnapshotIsLookedForInTheSnapshotsOfTheMaster(JenkinsRule r) throws Exception {
        start(true);
        r.jenkins.clouds.add(esxiCloud("Lab ESXi"));

        assertThat(check(r, null, "Lab ESXi", "master", true, "base", null).kind, is(FormValidation.Kind.OK));
        final FormValidation missing = check(r, null, "Lab ESXi", "master", true, "other", null);
        assertThat(missing.kind, is(FormValidation.Kind.ERROR));
        assertThat(missing.getMessage(), containsString("snapshot"));
    }

    @Test
    void aTargetHostIsLookedForAmongTheHostsOfTheCloud(JenkinsRule r) throws Exception {
        start(true);
        r.jenkins.clouds.add(esxiCloud("Lab ESXi"));

        final FormValidation missing = check(r, null, "Lab ESXi", "master", false, null, "esxi-elsewhere");

        assertThat(missing.kind, is(FormValidation.Kind.ERROR));
        assertThat(missing.getMessage(), containsString("esxi-elsewhere"));
    }

    @Test
    void theCloudOfAFolderIsFoundInTheFolder(JenkinsRule r) throws Exception {
        start(true);
        final Folder folder = r.jenkins.createProject(Folder.class, "lab");
        folder.addProperty(new FolderVSphereCloudProperty(List.of(esxiCloud("Folder ESXi"))));

        final FormValidation result = check(r, folder, "Folder ESXi", "master", true, null, null);

        assertThat(result.renderHtml(), result.kind, is(FormValidation.Kind.OK));
    }

    @Test
    void anEsxiCloudThatIsNotSavedYetIsToBeSavedFirst(JenkinsRule r) {
        final FormValidation result = descriptor(r)
                .doTestCloneParameters(
                        null,
                        "Not saved yet",
                        "esxi.example.com",
                        false,
                        "esxi-password",
                        "FINGERPRINT",
                        "master",
                        false,
                        false,
                        null,
                        null,
                        null);

        assertThat(result.kind, is(FormValidation.Kind.WARNING));
        assertThat(result.getMessage(), containsString("save the cloud first"));
    }

    @Test
    void theButtonOfATemplateOfAnEsxiCloudChecksItOverSsh(JenkinsRule r) throws Exception {
        start(true);
        // the settings of the ESXi host of esxiCloud(), as those of the connection of a cloud with a template
        final String backend = jenkins.model.Jenkins.XSTREAM2
                .toXML(esxiCloud("Lab ESXi").getVsConnectionConfig().getBackend())
                .replace(
                        "<org.jenkinsci.plugins.vsphere.EsxiSshBackendConfig>",
                        "<backend class=\"org.jenkinsci.plugins.vsphere.EsxiSshBackendConfig\">")
                .replace("</org.jenkinsci.plugins.vsphere.EsxiSshBackendConfig>", "</backend>");
        final vSphereCloud cloud = (vSphereCloud) jenkins.model.Jenkins.XSTREAM2.fromXML(String.join(
                "\n",
                "<org.jenkinsci.plugins.vsphere.vSphereCloud>",
                "  <name>Lab ESXi</name>",
                "  <vsDescription>Lab ESXi</vsDescription>",
                "  <vsConnectionConfig>",
                "    <vsHost>127.0.0.1</vsHost>",
                backend,
                "  </vsConnectionConfig>",
                "  <templates>",
                "    <org.jenkinsci.plugins.vsphere.vSphereCloudSlaveTemplate>",
                "      <cloneNamePrefix>a-</cloneNamePrefix>",
                "      <masterImageName>master</masterImageName>",
                "      <useSnapshot>true</useSnapshot>",
                "      <numberOfExecutors>1</numberOfExecutors>",
                "      <mode>NORMAL</mode>",
                "    </org.jenkinsci.plugins.vsphere.vSphereCloudSlaveTemplate>",
                "  </templates>",
                "</org.jenkinsci.plugins.vsphere.vSphereCloud>"));
        assertThat(cloud.getVsConnectionConfig().getEsxiSsh().getPort(), is(server.port()));
        assertThat(cloud.getTemplates().size(), is(1));
        r.jenkins.clouds.add(cloud);

        try (JenkinsRule.WebClient wc = r.createWebClient()) {
            final HtmlPage page = wc.goTo(cloud.getUrl() + "configure");
            // the button is in the advanced settings of the template
            for (Object advanced : page.getByXPath("//button[contains(@class,'advanced-button')]")) {
                if (((DomElement) advanced).isDisplayed()) {
                    ((DomElement) advanced).click();
                }
            }
            wc.waitForBackgroundJavaScript(2000);
            final DomElement button =
                    (DomElement) page.getByXPath("//button[@data-validate-button-method='testCloneParameters']")
                            .get(0);
            button.click();
            wc.waitForBackgroundJavaScript(20_000);

            assertThat(button.getParentNode().asNormalizedText(), containsString("Success"));
        }
    }
}
