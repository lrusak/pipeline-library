/*
 * What buildFreeBSD, buildWindows and buildDarwin share. Each passes the values it has always used,
 * so that they can be made uniform one at a time.
 */

import groovy.transform.Field
import hudson.plugins.throttleconcurrents.ThrottleJobProperty

@Field final List RELEASE_BRANCHES = ['Nexus', 'Omega', 'Piers']

/**
 * A workspace of its own for each release branch of xbmc's own repository, or a PR to one: the branch's
 * name after the separator.
 */
@NonCPS
String workspaceSuffix(String repo, String revision, String ghRepository, String targetBranch, String separator) {
  if (repo == 'xbmc' && revision in RELEASE_BRANCHES) {
    return separator + revision
  }
  if (ghRepository == 'xbmc/xbmc' && targetBranch in RELEASE_BRANCHES) {
    return separator + targetBranch
  }
  return ''
}

@NonCPS
void addThrottleCategory(String name, int perNode, int total) {
  ThrottleJobProperty.DescriptorImpl descriptor = ThrottleJobProperty.fetchDescriptor()
  if (descriptor.getCategories().every { it.getCategoryName() != name }) {
    descriptor.getCategories().add(new ThrottleJobProperty.ThrottleCategory(name, perNode, total, null))
    descriptor.save()
  }
}

/**
 * Checks `revision` of `repo`'s xbmc out and names the build after it. The freestyle jobs retried the
 * checkout 4 times: five attempts. `pullId` adds that PR's refs; `reference` is the clone to borrow
 * objects from, and `timeout` and `honorRefspec` are the clone's. Returns the SCM variables.
 */
Map checkoutRevision(Map o) {
  String refspec = "+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/${o.repo}/*"
  if (o.pullId) {
    refspec += " +refs/pull/${o.pullId}/*:refs/remotes/origin/pr/${o.pullId}/* +refs/pull/${o.pullId}/*:refs/remotes/${o.repo}/pr/${o.pullId}/*"
  }
  Map scm = retry(5) {
    checkout([$class: 'GitSCM',
      branches: [[name: o.revision]],
      browser: [$class: 'GithubWeb', repoUrl: "https://github.com/${o.repo}/xbmc/"],
      userRemoteConfigs: [[url: "https://github.com/${o.repo}/xbmc.git", credentialsId: 'github-app-xbmc', refspec: refspec]],
      extensions: [
        [$class: 'CloneOption', shallow: false, noTags: false, reference: o.reference, timeout: o.timeout, depth: 0,
         honorRefspec: o.honorRefspec != false],
        [$class: 'CheckoutOption', timeout: 20],
        [$class: 'PruneStaleBranch'],
      ]])
  }
  currentBuild.displayName = "${o.repo}-${o.revision}-${scm.GIT_COMMIT.take(7)}-#${env.BUILD_NUMBER}"
  return scm
}
