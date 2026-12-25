package com.patbaumgartner.socialcrossposter.publish;

import java.util.List;

/**
 * One remote action with its append-only attempts for the history detail view ( steps
 * 4-5). The original delivery row is never modified by a remote action; the action
 * outcome and redacted attempts stay auditable here.
 */
public record RemoteActionDetail(RemoteAction action, List<RemoteActionAttempt> attempts) {

}
