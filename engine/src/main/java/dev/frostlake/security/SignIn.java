/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.frostlake.security;

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.User;

import java.util.Objects;

/**
 * A sign-in that held when a session began: the user, and the login name and password they had. The session goes on
 * for as long as the user is there and enabled; the name and the password open no further request once either has
 * changed.
 */
public final class SignIn {

    private final User user;
    private final String loginName;
    private final String password;

    /**
     * @param user the user who has just signed in
     */
    public SignIn(final User user) {
        this.user = user;
        this.loginName = user.getLoginName();
        this.password = user.getPassword();
    }

    /**
     * Whether the user may still use the session: a user who was dropped, one of the same name created since, and a
     * disabled one may not.
     *
     * @param catalog the catalog holding the users
     * @return whether the session goes on
     */
    public boolean userStands(final Catalog catalog) {
        return user.isEnabled() && catalog.hasUserExact(user.getName())
            && catalog.getUserExact(user.getName()) == user;
    }

    /**
     * Whether the name and the password given then would sign the user in now.
     *
     * @param catalog the catalog holding the users
     * @return whether they still hold
     */
    public boolean credentialsHold(final Catalog catalog) {
        return userStands(catalog) && Objects.equals(password, user.getPassword())
            && Objects.equals(loginName, user.getLoginName());
    }
}
