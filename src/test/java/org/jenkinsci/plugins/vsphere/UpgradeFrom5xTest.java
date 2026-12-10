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
package org.jenkinsci.plugins.vsphere;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import hudson.model.Node;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.jenkinsci.plugins.vsphere.VSphereConnectionConfig.BackendType;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * A {@code $JENKINS_HOME} as the 5.x releases of the plugin saved it (the old class names, and the settings of the
 * connection flat next to its host) is read as before, and is saved in the new layout from then on.
 */
@WithJenkins
class UpgradeFrom5xTest {

    private static final String CONFIG_5X = String.join(
            "\n",
            "<?xml version='1.1' encoding='UTF-8'?>",
            "<hudson>",
            "  <clouds>",
            "    <org.jenkinsci.plugins.vSphereCloud plugin=\"vsphere-cloud@2.27\">",
            "      <name>Company vSphere</name>",
            "      <vsDescription>Company vSphere</vsDescription>",
            "      <maxOnlineSlaves>0</maxOnlineSlaves>",
            "      <vsConnectionConfig>",
            "        <vsHost>https://company-vsphere</vsHost>",
            "        <allowUntrustedCertificate>true</allowUntrustedCertificate>",
            "        <credentialsId>vsphere-creds</credentialsId>",
            "        <httpClientClassName>WSClient</httpClientClassName>",
            "      </vsConnectionConfig>",
            "      <instanceCap>10</instanceCap>",
            "      <useNoDelayProvisioner>false</useNoDelayProvisioner>",
            "      <templates>",
            "        <org.jenkinsci.plugins.vSphereCloudSlaveTemplate>",
            "          <configVersion>1</configVersion>",
            "          <cloneNamePrefix>linux-</cloneNamePrefix>",
            "          <masterImageName>linux-template</masterImageName>",
            "          <useSnapshot>false</useSnapshot>",
            "          <linkedClone>false</linkedClone>",
            "          <templateInstanceCap>2</templateInstanceCap>",
            "          <numberOfExecutors>1</numberOfExecutors>",
            "          <remoteFS>/home/jenkins</remoteFS>",
            "          <labelString>linux</labelString>",
            "          <mode>NORMAL</mode>",
            "          <forceVMLaunch>true</forceVMLaunch>",
            "          <waitForVMTools>true</waitForVMTools>",
            "          <launchDelay>60</launchDelay>",
            "          <limitedRunCount>0</limitedRunCount>",
            "          <saveFailure>false</saveFailure>",
            "          <instancesMin>0</instancesMin>",
            "          <nodeProperties/>",
            "          <guestInfoProperties/>",
            "          <launcher class=\"hudson.slaves.JNLPLauncher\">",
            "            <workDirSettings>",
            "              <disabled>false</disabled>",
            "              <internalDir>remoting</internalDir>",
            "              <failIfWorkDirIsMissing>false</failIfWorkDirIsMissing>",
            "            </workDirSettings>",
            "            <webSocket>false</webSocket>",
            "          </launcher>",
            "          <retentionStrategy class=\"org.jenkinsci.plugins.vsphere.RunOnceCloudRetentionStrategy\">",
            "            <idleMinutes>2</idleMinutes>",
            "          </retentionStrategy>",
            "          <reconfigureSteps/>",
            "        </org.jenkinsci.plugins.vSphereCloudSlaveTemplate>",
            "      </templates>",
            "    </org.jenkinsci.plugins.vSphereCloud>",
            "  </clouds>",
            "</hudson>");

    private static final String STATIC_AGENT_5X = String.join(
            "\n",
            "<?xml version='1.1' encoding='UTF-8'?>",
            "<org.jenkinsci.plugins.vSphereCloudSlave plugin=\"vsphere-cloud@2.27\">",
            "  <name>static-vm</name>",
            "  <description></description>",
            "  <remoteFS>/home/jenkins</remoteFS>",
            "  <numExecutors>1</numExecutors>",
            "  <mode>NORMAL</mode>",
            "  <retentionStrategy class=\"hudson.slaves.RetentionStrategy$Always\"/>",
            "  <launcher class=\"org.jenkinsci.plugins.vSphereCloudLauncher\">",
            "    <overrideLaunchSupported>false</overrideLaunchSupported>",
            "    <vsDescription>Company vSphere</vsDescription>",
            "    <vmName>static-vm</vmName>",
            "    <waitForVMTools>true</waitForVMTools>",
            "    <snapName></snapName>",
            "    <launchDelay>60</launchDelay>",
            "    <LimitedTestRunCount>0</LimitedTestRunCount>",
            "  </launcher>",
            "  <label>static</label>",
            "  <nodeProperties/>",
            "  <vsDescription>Company vSphere</vsDescription>",
            "  <vmName>static-vm</vmName>",
            "  <snapName></snapName>",
            "  <waitForVMTools>true</waitForVMTools>",
            "  <launchDelay>60</launchDelay>",
            "  <idleOption>Shutdown</idleOption>",
            "  <LimitedTestRunCount>0</LimitedTestRunCount>",
            "</org.jenkinsci.plugins.vSphereCloudSlave>");

    private static void writeHomeOf5x(JenkinsRule r) throws Exception {
        final File root = r.jenkins.getRootDir();
        Files.writeString(new File(root, "config.xml").toPath(), CONFIG_5X, StandardCharsets.UTF_8);
        final File node = new File(root, "nodes/static-vm");
        Files.createDirectories(node.toPath());
        Files.writeString(new File(node, "config.xml").toPath(), STATIC_AGENT_5X, StandardCharsets.UTF_8);
    }

    private static void assertCloudIsAsIn5x(JenkinsRule r) {
        assertThat(r.jenkins.clouds, hasSize(1));
        assertThat(r.jenkins.clouds.get(0), instanceOf(vSphereCloud.class));
        final vSphereCloud cloud = (vSphereCloud) r.jenkins.clouds.get(0);
        assertThat(cloud.getVsDescription(), is("Company vSphere"));
        assertThat(cloud.getInstanceCap(), is(10));

        final VSphereConnectionConfig config = cloud.getVsConnectionConfig();
        assertThat(config.getVsHost(), is("https://company-vsphere"));
        assertThat(config.getBackendType(), is(BackendType.VCENTER));
        assertThat(config.getVCenter().getCredentialsId(), is("vsphere-creds"));
        assertThat(config.getVCenter().getAllowUntrustedCertificate(), is(true));
        assertThat(config.getVCenter().getHttpClientClassName(), is("WSClient"));

        assertThat(cloud.getTemplates(), hasSize(1));
        final vSphereCloudSlaveTemplate template = cloud.getTemplates().get(0);
        assertThat(template.getMasterImageName(), is("linux-template"));
        assertThat(template.getLabelString(), is("linux"));
        assertThat(template.getTemplateInstanceCap(), is(2));
        assertThat(template.getRetentionStrategy(), instanceOf(RunOnceCloudRetentionStrategy.class));
    }

    private static void assertAgentIsAsIn5x(JenkinsRule r) {
        final Node node = r.jenkins.getNode("static-vm");
        assertThat(node, instanceOf(vSphereCloudSlave.class));
        final vSphereCloudSlave agent = (vSphereCloudSlave) node;
        assertThat(agent.getVsDescription(), is("Company vSphere"));
        assertThat(agent.getVmName(), is("static-vm"));
        assertThat(agent.getLabelString(), is("static"));
        assertThat(agent.getLauncher(), instanceOf(vSphereCloudLauncher.class));
    }

    @Test
    void theCloudsAndTheAgentsOf5xAreLoaded(JenkinsRule r) throws Exception {
        writeHomeOf5x(r);

        r.jenkins.reload();

        assertCloudIsAsIn5x(r);
        assertAgentIsAsIn5x(r);
    }

    @Test
    void whatWasLoadedFrom5xIsSavedInTheNewLayoutAndLoadedAgain(JenkinsRule r) throws Exception {
        writeHomeOf5x(r);
        r.jenkins.reload();

        r.jenkins.save();
        r.jenkins.getNode("static-vm").save();
        final String config =
                Files.readString(new File(r.jenkins.getRootDir(), "config.xml").toPath(), StandardCharsets.UTF_8);
        final String agent = Files.readString(
                new File(r.jenkins.getRootDir(), "nodes/static-vm/config.xml").toPath(), StandardCharsets.UTF_8);

        assertThat(config, containsString("<org.jenkinsci.plugins.vsphere.vSphereCloud"));
        assertThat(config, containsString("<org.jenkinsci.plugins.vsphere.vSphereCloudSlaveTemplate"));
        assertThat(config, not(containsString("<org.jenkinsci.plugins.vSphereCloud")));
        assertThat(config, containsString("<backend class=\"org.jenkinsci.plugins.vsphere.VCenterBackendConfig\">"));
        assertThat(config.split("<credentialsId>", -1).length - 1, is(1));
        assertThat(agent, containsString("<org.jenkinsci.plugins.vsphere.vSphereCloudSlave"));
        assertThat(agent, containsString("org.jenkinsci.plugins.vsphere.vSphereCloudLauncher"));
        assertThat(agent, not(containsString("org.jenkinsci.plugins.vSphereCloud")));

        r.jenkins.reload();

        assertCloudIsAsIn5x(r);
        assertAgentIsAsIn5x(r);
    }
}
