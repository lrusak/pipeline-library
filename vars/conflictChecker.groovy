/*
 * Runs on each push to xbmc: brings the master branch of the forks the token can push to up to
 * date, then labels and comments on the open pull requests that no longer merge. It replaces the
 * GitHub-ConflictChecker freestyle job. DRY_RUN only says what would change.
 */

import groovy.transform.Field
import org.kohsuke.github.GHDirection
import org.kohsuke.github.GHIssueState
import org.kohsuke.github.GHPullRequestQueryBuilder
import org.kohsuke.github.GitHub
import org.kohsuke.github.GitHubBuilder

// The jenkins4kodi user's token: the forks are its own list of repositories
@Field final String TOKEN_ID = '13e4b3a0-8fff-4dc6-b283-677ebd4604e3'
@Field final String LABEL = 'Rebase needed'

def call() {
  pipeline {
    agent {
      label 'gotham'
    }
    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '10'))
      timeout(time: 60, unit: 'MINUTES')
      skipDefaultCheckout()
    }
    triggers {
      githubPush()
    }
    parameters {
      booleanParam(name: 'DRY_RUN', defaultValue: false,
          description: 'Only list the forks and pull requests that would be changed.')
    }
    stages {
      // The push trigger watches the repositories the job has checked out
      stage('Checkout') {
        steps {
          checkout([$class: 'GitSCM',
              branches: [[name: '*/master']],
              userRemoteConfigs: [[url: 'https://github.com/xbmc/xbmc.git']],
              extensions: [[$class: 'CloneOption', shallow: true, depth: 1, noTags: true, honorRefspec: true]]])
        }
      }
      stage('Update forks') {
        steps {
          script {
            withCredentials([string(credentialsId: TOKEN_ID, variable: 'GITHUB_TOKEN')]) {
              updateForks(env.GITHUB_TOKEN, params.DRY_RUN?.toString() == 'true')
            }
          }
        }
      }
      stage('Check pull requests') {
        steps {
          script {
            withCredentials([string(credentialsId: TOKEN_ID, variable: 'GITHUB_TOKEN')]) {
              checkPullRequests(env.GITHUB_TOKEN, params.DRY_RUN?.toString() == 'true')
            }
          }
        }
      }
    }
  }
}

void updateForks(String token, boolean dryRun) {
  String sha = masterSha(token)
  for (String fork : forks(token)) {
    if (dryRun) {
      echo "Would update ${fork} to ${sha}"
    } else if (!updateMaster(token, fork, sha)) {
      echo "Could not update ${fork}"
    }
  }
}

void checkPullRequests(String token, boolean dryRun) {
  for (Map pr : openPullRequests(token)) {
    echo "PR#${pr.number}: ${pr.title}"
    if (pr.labels.contains(LABEL) || mergeableState(token, pr.number) != false) {
      continue
    }
    String message = "@${pr.author} this needs a rebase"
    if (dryRun) {
      echo "Would label PR#${pr.number} and comment: ${message}"
      continue
    }
    echo message
    addLabel(token, pr.number, LABEL)
    sleep(time: 1, unit: 'SECONDS')
    comment(token, pr.number, message)
  }
}

/** Whether a pull request merges, or null when GitHub does not say after a minute. */
Boolean mergeableState(String token, int number) {
  Boolean state = mergeable(token, number)
  // GitHub works it out after being asked, and can leave it unknown indefinitely
  for (int tries = 0; state == null && tries < 15; tries++) {
    sleep(time: 4, unit: 'SECONDS')
    state = mergeable(token, number)
  }
  return state
}

/////////////////////////////
// GitHub API calls, outside CPS

@NonCPS
GitHub connect(String token) {
  return new GitHubBuilder().withOAuthToken(token).build()
}

@NonCPS
String masterSha(String token) {
  return connect(token).getRepository('xbmc/xbmc').getRef('heads/master').getObject().getSha()
}

@NonCPS
List forks(String token) {
  List names = []
  for (repo in connect(token).getMyself().listRepositories()) {
    if (repo.isFork() && repo.getName() == 'xbmc' && repo.hasPushAccess()) {
      names << repo.getFullName()
    }
  }
  return names
}

/** Moves a fork's master forward. A fork with commits of its own is left alone. */
@NonCPS
boolean updateMaster(String token, String fork, String sha) {
  try {
    connect(token).getRepository(fork).getRef('heads/master').updateTo(sha)
    return true
  } catch (IOException e) {
    return false
  }
}

/** The open pull requests, the longest untouched first. */
@NonCPS
List openPullRequests(String token) {
  def query = connect(token).getRepository('xbmc/xbmc').queryPullRequests()
  query.state(GHIssueState.OPEN)
  query.sort(GHPullRequestQueryBuilder.Sort.UPDATED)
  query.direction(GHDirection.ASC)
  List prs = []
  for (pr in query.list()) {
    prs << [number: pr.getNumber(), title: pr.getTitle(), author: pr.getUser().getLogin(),
            labels: pr.getLabels().collect { it.getName() }]
  }
  return prs
}

@NonCPS
Boolean mergeable(String token, int number) {
  return connect(token).getRepository('xbmc/xbmc').getPullRequest(number).getMergeable()
}

@NonCPS
void addLabel(String token, int number, String label) {
  connect(token).getRepository('xbmc/xbmc').getPullRequest(number).addLabels(label)
}

@NonCPS
void comment(String token, int number, String message) {
  connect(token).getRepository('xbmc/xbmc').getPullRequest(number).comment(message)
}
