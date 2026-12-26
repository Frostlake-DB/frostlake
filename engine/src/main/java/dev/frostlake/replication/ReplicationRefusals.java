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

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.metastore.QualifiedName;

import java.io.IOException;
import java.net.UnknownHostException;

/** The sentences the replication statements refuse in. */
public final class ReplicationRefusals {

    /**
     * The sentence a refresh is refused in when an object of the primary refers to one of another database
     * (documented); what is missing follows it.
     */
    public static final String DANGLING_REFERENCES =
        "Dangling references in the snapshot. Correct the errors before refreshing again.";

    private ReplicationRefusals() {
    }

    /**
     * An account identifier of more parts than an organization and an account.
     *
     * @param parts the identifier's parts
     * @return the refusal
     */
    public static RuntimeException tooManyQualifiers(final String[] parts) {
        return new RuntimeException(SqlCompilationError.inline("account identifier '"
            + SqlIdentifiers.spellAlreadyCanonicalPath(QualifiedName.join(parts)) + "' has too many qualifiers"));
    }

    /**
     * An account this engine knows no peer for, where unknown accounts are refused.
     *
     * @param account the account as named
     * @return the refusal
     */
    public static RuntimeException unknownAccount(final AccountName account) {
        return new RuntimeException(SqlCompilationError.of("Account '" + account.spelled()
            + "' does not exist or not authorized."));
    }

    /**
     * A primary its account does not hold.
     *
     * @param account      the account asked
     * @param databaseName the database asked for
     * @return the refusal
     */
    public static RuntimeException primaryMissing(final AccountName account, final String databaseName) {
        return new RuntimeException("Primary database '" + account.spelled() + "." + databaseName
            + "' does not exist or not authorized.");
    }

    /**
     * A database of another account that is no primary, or whose replication is not enabled to the asking account.
     *
     * @param account      the account asked
     * @param databaseName the database asked for
     * @param asking       the account that asked
     * @return the refusal
     */
    public static RuntimeException notEnabled(final AccountName account, final String databaseName,
                                              final AccountName asking) {
        return new RuntimeException("Replication of database '" + account.spelled() + "." + databaseName
            + "' is not enabled to account '" + asking.spelled() + "'.");
    }

    /**
     * A primary's statement on a secondary database.
     *
     * @param databaseName the database
     * @return the refusal
     */
    public static RuntimeException secondary(final String databaseName) {
        return new RuntimeException("Database '" + databaseName + "' is a secondary database.");
    }

    /**
     * A drop or a replacement of a primary that has secondary databases, which only their drop allows (documented).
     *
     * @param databaseName the primary
     * @param secondary    one of its secondary databases, with its account
     * @return the refusal
     */
    public static RuntimeException hasSecondaries(final String databaseName, final String secondary) {
        return new RuntimeException("Database '" + databaseName + "' cannot be dropped: it is the primary of the"
            + " secondary database '" + secondary + "'.");
    }

    /**
     * A secondary's statement on a database that is none.
     *
     * @param databaseName the database
     * @return the refusal
     */
    public static RuntimeException notSecondary(final String databaseName) {
        return new RuntimeException("Database '" + databaseName + "' is not a secondary database.");
    }

    /**
     * A change of a secondary database, or of an object in it.
     *
     * @param databaseName the database
     * @return the refusal
     */
    public static RuntimeException readOnly(final String databaseName) {
        return new RuntimeException("Database '" + databaseName + "' is read-only");
    }

    /**
     * A secondary database whose primary's account this engine knows no peer for.
     *
     * @param databaseName the secondary database
     * @param primary      its primary as declared
     * @return the refusal
     */
    public static RuntimeException primaryUnreachable(final String databaseName, final String primary) {
        return new RuntimeException("Secondary database '" + databaseName + "' cannot be refreshed: the account of"
            + " its primary '" + primary + "' is not known to this account.");
    }

    /**
     * A server that could not be asked, or whose answer could not be read whole.
     *
     * @param account the account it is configured as
     * @param url     its URL
     * @param failure what went wrong
     * @return the refusal
     */
    public static RuntimeException unreachable(final AccountName account, final String url,
                                               final IOException failure) {
        final String said = failure.getMessage();
        return new RuntimeException("Account '" + account.spelled() + "' could not be asked at " + url + ": "
            + (failure instanceof UnknownHostException ? "the host is unknown"
                : said == null ? failure.getClass().getSimpleName() : said), failure);
    }

    /**
     * A server that is not the account a request was meant for.
     *
     * @param meant the account the request names
     * @param own   the account the server is
     * @return the refusal
     */
    public static RuntimeException anotherAccount(final AccountName meant, final AccountName own) {
        return new RuntimeException("The server is account '" + own.spelled() + "', not '" + meant.spelled() + "'.");
    }
}
