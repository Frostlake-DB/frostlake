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

import java.time.Instant;

/**
 * An external listing: a share offered to the accounts its manifest names. Frostlake keeps the manifest as it was
 * written, a draft of it beside the one that is published, and the listing's state; no marketplace reviews a listing
 * and no other account reads one.
 */
public class Listing extends SqlObject {

    private String globalName;
    private String share;
    private String draft;
    private String published;
    private ListingState state = ListingState.DRAFT;
    private boolean inReview;
    private Instant updatedOn;
    private Instant publishedOn;

    /** @param name the listing's canonical name */
    public Listing(final String name) {
        super(name);
        this.owner = "ACCOUNTADMIN";
    }

    @Override
    public String getObjectType() {
        return "LISTING";
    }

    /** The name the listing has among all accounts' listings. */
    public String getGlobalName() {
        return globalName;
    }

    public void setGlobalName(final String globalName) {
        this.globalName = globalName;
    }

    /** The share the listing offers, or null for one that names none yet. */
    public String getShare() {
        return share;
    }

    public void setShare(final String share) {
        this.share = share;
    }

    /** The manifest that is not published yet, or null when the published one has no change waiting. */
    public String getDraft() {
        return draft;
    }

    public void setDraft(final String draft) {
        this.draft = draft;
    }

    /** The manifest that was published last, or null for a listing never published. */
    public String getPublished() {
        return published;
    }

    public void setPublished(final String published) {
        this.published = published;
    }

    /** Whether the listing is a draft, published or unpublished. */
    public ListingState getState() {
        return state;
    }

    public void setState(final ListingState state) {
        this.state = state;
    }

    /** Whether the listing was sent to the marketplace's review, which no one answers here. */
    public boolean isInReview() {
        return inReview;
    }

    public void setInReview(final boolean inReview) {
        this.inReview = inReview;
    }

    /** When the listing was last changed. */
    public Instant getUpdatedOn() {
        return updatedOn;
    }

    public void setUpdatedOn(final Instant updatedOn) {
        this.updatedOn = updatedOn;
    }

    /** When the listing was last published, or null. */
    public Instant getPublishedOn() {
        return publishedOn;
    }

    public void setPublishedOn(final Instant publishedOn) {
        this.publishedOn = publishedOn;
    }
}
