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
package dev.frostlake.replication;

import dev.frostlake.config.AccountIdentity;
import dev.frostlake.metastore.QualifiedName;

import java.util.Locale;

/**
 * An account as a replication statement names it: {@code organization.account}, or the account's locator alone.
 * Names compare without regard to case, as the account identifiers of an organization do.
 */
public final class AccountName {

    private final String organization;
    private final String account;

    private AccountName(final String organization, final String account) {
        this.organization = organization;
        this.account = account;
    }

    /**
     * @param parts the identifier's parts: an organization and an account, or a locator alone
     * @return the account named
     */
    public static AccountName of(final String[] parts) {
        return parts.length == 1 ? new AccountName(null, parts[0]) : new AccountName(parts[0], parts[1]);
    }

    /**
     * @param identity an account's identity
     * @return the account by its organization and its name
     */
    public static AccountName of(final AccountIdentity identity) {
        return new AccountName(identity.getOrganization(), identity.getAccountName());
    }

    /**
     * @param spelled an account as {@link #spelled} spells it
     * @return the account
     */
    public static AccountName parse(final String spelled) {
        final QualifiedName name = QualifiedName.parse(spelled);
        return name.size() == 1 ? new AccountName(null, name.part(0)) : new AccountName(name.part(0), name.part(1));
    }

    /** @return the organization, or null for an account named by its locator */
    public String organization() {
        return organization;
    }

    /** @return the account's name, or its locator where no organization is named */
    public String account() {
        return account;
    }

    /** @return the account as it is kept and listed: {@code ORGANIZATION.ACCOUNT}, or the locator */
    public String spelled() {
        return organization == null ? account : QualifiedName.join(organization, account);
    }

    /**
     * Whether this names an account: by its organization and name, or by its locator.
     *
     * @param identity the account
     * @return whether it is the one named
     */
    public boolean names(final AccountIdentity identity) {
        if (organization == null) {
            return same(account, identity.getAccountLocator());
        }
        return same(organization, identity.getOrganization()) && same(account, identity.getAccountName());
    }

    /** The key accounts are registered and configured under: the names in upper case. */
    String key() {
        return spelled().toUpperCase(Locale.ROOT);
    }

    private static boolean same(final String one, final String other) {
        return one != null && other != null && one.equalsIgnoreCase(other);
    }
}
