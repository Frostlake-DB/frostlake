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
package dev.frostlake.metastore.model;

import dev.frostlake.metastore.SqlObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An outbound share: an account-level object naming the accounts a database's objects are shared with. It keeps its
 * comment, its accounts and what was granted to it; no other account ever reads through it.
 */
public class Share extends SqlObject {

    private final List<String> accounts = new ArrayList<>();
    private final ShareGrantee grantee;
    private boolean secureObjectsOnly = true;

    /** @param name the share's canonical name */
    public Share(final String name) {
        super(name);
        this.owner = "ACCOUNTADMIN";
        this.grantee = new ShareGrantee(name);
    }

    @Override
    public String getObjectType() {
        return "SHARE";
    }

    /** The accounts the share reaches, each as its dotted canonical name, in the order they were added. */
    public List<String> getAccounts() {
        return accounts;
    }

    /** What is granted to the share: privileges on objects, and database roles. */
    public ShareGrantee getGrantee() {
        return grantee;
    }

    /** Whether only secure views and secure functions are granted to the share, as they are unless it says not. */
    public boolean isSecureObjectsOnly() {
        return secureObjectsOnly;
    }

    /** @param secureObjectsOnly whether only secure views and secure functions are granted to the share */
    public void setSecureObjectsOnly(final boolean secureObjectsOnly) {
        this.secureObjectsOnly = secureObjectsOnly;
    }

    /** The database shared: the one the share holds USAGE on, or null while there is none. */
    public String getSharedDatabase() {
        for (final Map.Entry<String, Set<Privilege>> held : grantee.getAllPrivileges().entrySet()) {
            if (held.getKey().startsWith("DATABASE:") && held.getValue().contains(Privilege.USAGE)) {
                return held.getKey().substring("DATABASE:".length());
            }
        }
        return null;
    }
}
