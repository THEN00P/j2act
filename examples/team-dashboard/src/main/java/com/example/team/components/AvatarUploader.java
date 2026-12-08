package com.example.team.components;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import jakarta.inject.Inject;

import com.example.team.db.Users;
import com.example.team.stores.CurrentUser;
import j2act.View;
import j2act.ComponentTag;
import j2act.Upload;
import j2act.html.tags.DivTag;

/**
 * Headless upload wired to visible UI purely through mutation signals.
 * Temp assembly, resume, server-enforced limits and failure cleanup are
 * framework-owned; the DB commit is a one-shot onSuccess, not an effect.
 */
public final class AvatarUploader extends ComponentTag<AvatarUploader> {

  @Inject private Users users;
  @Inject private CurrentUser currentUser;

  public static AvatarUploader avatarUploader() {
    return new AvatarUploader();
  }

  @Override protected View setup() {
    var up = createUpload()
      .withTarget("/var/app/uploads/avatars")
      .withNaming((orig, ctx) -> ctx.username() + "_" + ctx.timestamp() + "_" + orig)
      .withAccept("image/*")
      .withMaxFileSize("10MB")
      .withInvalidates("user", userId)
      .onSuccess(ref -> users.updateAvatar(userId, ref.path()));
    return () -> {
    long userId = currentUser.userId();

    return div(
      input()
        .withType("file")
        .withAccept("image/*")
        .onChange(e -> up.mutate(e.file())),
      up.isPending()
        ? progress()
            .withMax("100")
            .withValue(String.valueOf(up.progress()))
        : null,
      up.isError()
        ? p(up.error().getMessage())
        : null,
      up.isSuccess()
        ? img()
            .withSrc("/avatars/" + up.data().path().getFileName())
            .withAlt("Avatar preview")
        : null
    );
    };
  }
}
