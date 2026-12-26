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

/**
 * What a share holds: the privileges on the objects granted to it and the database roles, kept the way a role keeps
 * its own. It is no role of the account: no session acts as it, and a role of the same name is another grantee.
 */
public class ShareGrantee extends Role {

    /** @param share the share's canonical name */
    public ShareGrantee(final String share) {
        super(share);
        nameExactly(share);
    }

    /** A share keeps the case of its name. */
    @Override
    public void rename(final String newName) {
        nameExactly(newName);
    }
}
