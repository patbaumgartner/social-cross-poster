/**
 * Stateless per-platform strategy adapters receiving explicit workspace, destination and
 * credential context. second slice adds direct media upload: payloads may carry approved
 * private images ({@code MediaAttachment}) which upload-capable platforms send as
 * multipart files — never as public URLs.
 */
package com.patbaumgartner.socialcrossposter.platform;
