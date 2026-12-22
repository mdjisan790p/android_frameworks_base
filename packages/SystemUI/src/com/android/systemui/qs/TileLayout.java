package com.android.systemui.qs;

import static com.android.systemui.util.Utils.useQsMediaPlayer;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

import com.android.internal.logging.UiEventLogger;
import com.android.systemui.R;
import com.android.systemui.qs.QSPanel.QSTileLayout;
import com.android.systemui.qs.QSPanelControllerBase.TileRecord;
import com.android.systemui.qs.TileUtils;
import com.android.systemui.qs.tileimpl.HeightOverrideable;
import com.android.systemui.qs.tileimpl.QSTileViewImpl;

import java.util.ArrayList;

public class TileLayout extends ViewGroup implements QSTileLayout {

    public static final int NO_MAX_COLUMNS = 100;

    private static final String TAG = "TileLayout";

    private static final int NUM_COLUMNS_ID = R.integer.quick_settings_num_columns;

    protected int mColumns;
    protected int mCellWidth;
    protected int mCellHeightResId = R.dimen.qs_tile_height;
    protected int mCellHeight;
    protected int mMaxCellHeight;
    protected int mCellMarginHorizontal;
    protected int mCellMarginVertical;
    protected int mSidePadding;
    protected int mRows = 1;

    // Xandroid Android-17-style mixed tile sizes (full QS pages only, set by
    // PagedTileLayout): wide tiles are labelled pills spanning 2 of 4 units,
    // small tiles are round icon-only tiles spanning 1 unit. Size is per tile
    // spec (QsTileSizes, edited in the QS edit screen); tiles without an
    // override default to wide for the first four positions, small after.
    static final int MIXED_UNITS = 4;
    private boolean mMixedTileSizes;
    private int mMixedUnitWidth;
    // Cached crDroid tile settings, refreshed in updateResources(). Reading
    // them from Settings on every span/layout call put binder IPC on the QS
    // expansion and page-swipe frame path.
    private boolean mLabelHide;
    private boolean mVerticalLayout;
    // Cached per-record spans; recomputed only when records, offset or the
    // persisted sizes version change, not per measure/layout/squish frame.
    private int[] mSpanCache;
    private int mSpanCacheVersion = -1;
    private int mSpanCacheSize = -1;
    private int mSpanCacheOffset;
    private float mSmallLabelReveal;
    // Per-row heights in mixed layout: a row holding small tiles is taller
    // (card + name below the card, stock style); wide-only rows keep the
    // normal tile height. Recomputed in onMeasure from the packed spans.
    private int[] mRowHeights;
    private int mLastSquishStep = -1;
    // Global index of this page's first tile, for the default size rule.
    private int mTileIndexOffset;

    protected final ArrayList<TileRecord> mRecords = new ArrayList<>();
    protected boolean mListening;
    protected int mMaxAllowedRows = 3;

    // Prototyping with less rows
    private final boolean mLessRows;
    private int mMinRows = 1;
    private int mMaxColumns = NO_MAX_COLUMNS;
    private float mSquishinessFraction = 1f;
    private int mLastTileBottom;

    public TileLayout(Context context) {
        this(context, null);
    }

    public TileLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        setFocusableInTouchMode(true);
        mLessRows = ((Settings.System.getInt(context.getContentResolver(), "qs_less_rows", 0) != 0)
                || useQsMediaPlayer(context));
        updateResources();
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateResources();
    }

    @Override
    public int getOffsetTop(TileRecord tile) {
        return getTop();
    }

    public void setListening(boolean listening) {
        setListening(listening, null);
    }

    @Override
    public void setListening(boolean listening, UiEventLogger uiEventLogger) {
        if (mListening == listening) return;
        mListening = listening;
        for (TileRecord record : mRecords) {
            record.tile.setListening(this, mListening);
        }
    }

    @Override
    public boolean setMinRows(int minRows) {
        if (mMinRows != minRows) {
            mMinRows = minRows;
            updateResources();
            return true;
        }
        return false;
    }

    @Override
    public boolean setMaxColumns(int maxColumns) {
        mMaxColumns = maxColumns;
        return updateColumns();
    }

    public void setMixedTileSizes(boolean mixed) {
        mMixedTileSizes = mixed;
        mSpanCacheVersion = -1;
    }

    public void setTileIndexOffset(int offset) {
        mTileIndexOffset = offset;
        mSpanCacheVersion = -1;
    }

    /** Reveal fraction (0..1) for names under small icon-only tiles. */
    public void setSmallLabelReveal(float fraction) {
        if (Float.compare(mSmallLabelReveal, fraction) == 0) return;
        mSmallLabelReveal = fraction;
        for (TileRecord record : mRecords) {
            if (record.tileView instanceof QSTileViewImpl) {
                ((QSTileViewImpl) record.tileView).setSmallLabelReveal(fraction);
            }
        }
    }

    /** Span in grid units for the record at {@code index} on this page. */
    int spanForIndex(int index) {
        if (!isMixedTileSizesActive()) return 1;
        // Valid-flag cache: this runs per tile per measure/layout, so
        // it must not re-check the QsTileSizes version (lock + Settings
        // ensureLoaded) for every tile. Invalidation is explicit:
        // addTile/removeTile/removeAllViews/setMixedTileSizes/
        // setTileIndexOffset clear mSpanCacheVersion, and a size edit
        // in the customizer reaches here through PagedTileLayout's
        // version check -> distributeTiles -> removeAllViews/addTile.
        if (mSpanCache == null || mSpanCacheVersion < 0
                || mSpanCacheSize != mRecords.size()
                || mSpanCacheOffset != mTileIndexOffset) {
            mSpanCacheVersion = QsTileSizes.getVersion(mContext);
            mSpanCacheSize = mRecords.size();
            mSpanCacheOffset = mTileIndexOffset;
            mSpanCache = new int[mRecords.size()];
            for (int i = 0; i < mRecords.size(); i++) {
                TileRecord record = mRecords.get(i);
                String spec = record.tile != null ? record.tile.getTileSpec() : null;
                mSpanCache[i] = QsTileSizes.isWide(mContext, spec,
                        mTileIndexOffset + i) ? 2 : 1;
            }
        }
        return mSpanCache[index];
    }

    /** Span for a tile by global index, before it is assigned to a page. */
    static int spanForTile(Context context, TileRecord record, int globalIndex) {
        String spec = record.tile != null ? record.tile.getTileSpec() : null;
        return QsTileSizes.isWide(context, spec, globalIndex) ? 2 : 1;
    }

    /** Rows needed to pack the given spans on the 4-unit grid. */
    static int rowsForSpans(int[] spans, int count) {
        if (count == 0) return 0;
        int row = 0;
        int unit = 0;
        for (int i = 0; i < count; i++) {
            if (unit + spans[i] > MIXED_UNITS) {
                row++;
                unit = 0;
            }
            unit += spans[i];
        }
        return row + 1;
    }

    public boolean isMixedTileSizesActive() {
        // Only the portrait 2-column layout has room for the 4-unit grid.
        // Landscape (4 columns), a user column override, hidden labels or the
        // vertical tile layout keep the uniform grid instead of breaking.
        return mMixedTileSizes && mColumns == 2 && !mLabelHide && !mVerticalLayout;
    }

    public int getRowForTileIndex(int index) {
        if (!isMixedTileSizesActive()) {
            return index / mColumns;
        }
        int row = 0;
        int unit = 0;
        for (int i = 0; i < index && i < mRecords.size(); i++) {
            int span = spanForIndex(i);
            if (unit + span > MIXED_UNITS) {
                row++;
                unit = 0;
            }
            unit += span;
        }
        if (index < mRecords.size() && unit + spanForIndex(index) > MIXED_UNITS) {
            row++;
        }
        return row;
    }

    protected int rowsForTileCount(int count) {
        if (!isMixedTileSizesActive()) {
            return (count + mColumns - 1) / mColumns;
        }
        // Same packing as rowsForSpans without allocating an int[]
        // on the measure/updateMaxRows path.
        int row = 0;
        int unit = 0;
        for (int i = 0; i < count; i++) {
            // Exact spans when this page holds the tiles; default rule otherwise
            // (only used to cap rows before distribution).
            int span = i < mRecords.size() ? spanForIndex(i) : (i < 4 ? 2 : 1);
            if (unit + span > MIXED_UNITS) {
                row++;
                unit = 0;
            }
            unit += span;
        }
        return count == 0 ? 0 : row + 1;
    }

    private int capacityForRows(int rows) {
        if (!isMixedTileSizesActive()) {
            return mColumns * rows;
        }
        // Upper bound (all small); exact packing is simulated where it matters.
        return rows * MIXED_UNITS;
    }

    public void addTile(TileRecord tile) {
        mRecords.add(tile);
        mSpanCacheVersion = -1;
        tile.tile.setListening(this, mListening);
        addTileView(tile);
        if (mSmallLabelReveal != 0f && tile.tileView instanceof QSTileViewImpl) {
            ((QSTileViewImpl) tile.tileView).setSmallLabelReveal(mSmallLabelReveal);
        }
    }

    protected void addTileView(TileRecord tile) {
        addView(tile.tileView);
    }

    @Override
    public void removeTile(TileRecord tile) {
        mRecords.remove(tile);
        mSpanCacheVersion = -1;
        tile.tile.setListening(this, false);
        removeView(tile.tileView);
    }

    public void removeAllViews() {
        for (TileRecord record : mRecords) {
            record.tile.setListening(this, false);
        }
        mRecords.clear();
        mSpanCacheVersion = -1;
        super.removeAllViews();
    }

    public boolean updateResources() {
        mLabelHide = TileUtils.getQSTileLabelHide(mContext);
        mVerticalLayout = TileUtils.getQSTileVerticalLayout(mContext, 0);
        final Resources res = getResources();
        mMaxCellHeight = res.getDimensionPixelSize(mCellHeightResId);
        mCellMarginHorizontal = res.getDimensionPixelSize(R.dimen.qs_tile_margin_horizontal);
        mSidePadding = useSidePadding() ? mCellMarginHorizontal / 2 : 0;
        mCellMarginVertical= res.getDimensionPixelSize(R.dimen.qs_tile_margin_vertical);
        mMaxAllowedRows = Math.max(1, res.getInteger(R.integer.quick_settings_max_rows));
        if (mLessRows) mMaxAllowedRows = Math.max(mMinRows, mMaxAllowedRows - 1);
        return updateColumns();
    }

    protected boolean useSidePadding() {
        return true;
    }

    public boolean updateColumns() {
        int oldColumns = mColumns;
        mColumns = Math.min(getResourceColumns(), mMaxColumns);
        if (oldColumns != mColumns) {
            requestLayout();
            return true;
        }
        return false;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // If called with AT_MOST, it will limit the number of rows. If called with UNSPECIFIED
        // it will show all its tiles. In this case, the tiles have to be entered before the
        // container is measured. Any change in the tiles, should trigger a remeasure.
        final int numTiles = mRecords.size();
        final int width = MeasureSpec.getSize(widthMeasureSpec);
        final int availableWidth = width - getPaddingStart() - getPaddingEnd();
        final int heightMode = MeasureSpec.getMode(heightMeasureSpec);
        final boolean mixed = isMixedTileSizesActive();
        if (heightMode == MeasureSpec.UNSPECIFIED) {
            mRows = rowsForTileCount(numTiles);
        }
        final int gaps = mColumns - 1;
        mCellWidth =
                (availableWidth - (mCellMarginHorizontal * gaps) - mSidePadding * 2) / mColumns;
        if (mixed) {
            mMixedUnitWidth = (availableWidth
                    - mCellMarginHorizontal * (MIXED_UNITS - 1)) / MIXED_UNITS;
            mCellWidth = mMixedUnitWidth * 2 + mCellMarginHorizontal;
        }

        // Measure each QS tile.
        mCellHeight = getCellHeight();
        computeRowHeights();
        View previousView = this;
        int index = 0;
        for (TileRecord record : mRecords) {
            final boolean iconOnly = mixed && spanForIndex(index) == 1;
            index++;
            if (record.tileView.getVisibility() == GONE) continue;
            if (record.tileView instanceof QSTileViewImpl) {
                ((QSTileViewImpl) record.tileView).setIconOnly(iconOnly);
            }
            record.tileView.measure(
                    exactly(iconOnly ? mMixedUnitWidth : mCellWidth),
                    exactly(iconOnly ? getSmallTileHeight() : getCellHeight()));
            previousView = record.tileView.updateAccessibilityOrder(previousView);
        }

        int height = 0;
        for (int r = 0; r < mRows; r++) {
            height += rowHeight(r) + mCellMarginVertical;
        }
        height -= mCellMarginVertical;

        if (height < 0) height = 0;

        setMeasuredDimension(width, height);
    }

    /**
     * Determines the maximum number of rows that can be shown based on height. Clips at a minimum
     * of 1 and a maximum of mMaxAllowedRows.
     *
     * @param allowedHeight The height this view has visually available
     * @param tilesCount Upper limit on the number of tiles to show. to prevent empty rows.
     */
    public boolean updateMaxRows(int allowedHeight, int tilesCount) {
        // Add the cell margin in order to divide easily by the height + the margin below
        final int availableHeight =  allowedHeight + mCellMarginVertical;
        final int previousRows = mRows;
        mRows = availableHeight / (getCellHeight() + mCellMarginVertical);
        // Mixed layout: two wide rows plus the user's small-tile row choice
        // (2 or 3) per page.
        int maxRows = mMaxAllowedRows;
        if (isMixedTileSizesActive()) {
            // Explicit user choice (2 or 3 small rows) wins: the media
            // player less-rows rule and the height-derived cap must not
            // silently cut 3 back to 2. QS panel scrolls if needed.
            maxRows = Math.max(mMinRows, 2 + QsTileSizes.getSmallRows(mContext));
            mRows = maxRows;
        } else if (mRows < mMinRows) {
            mRows = mMinRows;
        } else if (mRows >= maxRows) {
            mRows = maxRows;
        }
        if (mRows > rowsForTileCount(tilesCount)) {
            mRows = rowsForTileCount(tilesCount);
        }
        return previousRows != mRows;
    }

    @Override
    public boolean hasOverlappingRendering() {
        return false;
    }

    protected static int exactly(int size) {
        return MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
    }

    protected int getCellHeight() {
        if (mLabelHide) {
            return getResources().getDimensionPixelSize(R.dimen.qs_quick_tile_size);
        }
        return mMaxCellHeight;
    }

    private void layoutTileRecords(int numRecords, boolean forLayout) {
        final boolean isRtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        if (isMixedTileSizesActive()) {
            layoutMixedTileRecords(numRecords, forLayout, isRtl);
            return;
        }
        int row = 0;
        int column = 0;
        mLastTileBottom = 0;

        // Layout each QS tile.
        final int tilesToLayout = Math.min(numRecords, mRows * mColumns);
        for (int i = 0; i < tilesToLayout; i++, column++) {
            // If we reached the last column available to layout a tile, wrap back to the next row.
            if (column == mColumns) {
                column = 0;
                row++;
            }

            final TileRecord record = mRecords.get(i);
            final int top = getRowTop(row);
            final int left = getColumnStart(isRtl ? mColumns - column - 1 : column);
            final int right = left + mCellWidth;
            final int bottom = top + record.tileView.getMeasuredHeight();
            if (forLayout) {
                record.tileView.layout(left, top, right, bottom);
            } else {
                record.tileView.setLeftTopRightBottom(left, top, right, bottom);
            }
            mLastTileBottom = bottom;
        }
    }

    private void layoutMixedTileRecords(int numRecords, boolean forLayout, boolean isRtl) {
        mLastTileBottom = 0;
        if (mMixedUnitWidth == 0) {
            final int availableWidth = getWidth() - getPaddingStart() - getPaddingEnd();
            mMixedUnitWidth = (availableWidth
                    - mCellMarginHorizontal * (MIXED_UNITS - 1)) / MIXED_UNITS;
        }
        final int totalWidth = mMixedUnitWidth * MIXED_UNITS
                + mCellMarginHorizontal * (MIXED_UNITS - 1);
        int row = 0;
        int unit = 0;
        for (int i = 0; i < numRecords; i++) {
            final int span = spanForIndex(i);
            if (unit + span > MIXED_UNITS) {
                unit = 0;
                row++;
            }
            if (row >= mRows) break;
            final TileRecord record = mRecords.get(i);
            final int width = span * mMixedUnitWidth + (span - 1) * mCellMarginHorizontal;
            final int xFromStart = unit * (mMixedUnitWidth + mCellMarginHorizontal);
            final int left = getPaddingStart() + (isRtl
                    ? totalWidth - xFromStart - width : xFromStart);
            final int top = getRowTop(row);
            final int right = left + width;
            final int bottom = top + record.tileView.getMeasuredHeight();
            if (forLayout) {
                record.tileView.layout(left, top, right, bottom);
            } else {
                record.tileView.setLeftTopRightBottom(left, top, right, bottom);
            }
            mLastTileBottom = Math.max(mLastTileBottom, bottom);
            unit += span;
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        layoutTileRecords(mRecords.size(), true /* forLayout */);
    }

    /** Small-tile cell height: card plus the name below it. */
    protected int getSmallTileHeight() {
        return getResources().getDimensionPixelSize(R.dimen.qs_small_tile_height);
    }

    private void computeRowHeights() {
        if (!isMixedTileSizesActive()) {
            mRowHeights = null;
            return;
        }
        int rows = Math.max(mRows, rowsForTileCount(mRecords.size()));
        mRowHeights = new int[Math.max(rows, 1)];
        for (int r = 0; r < mRowHeights.length; r++) {
            mRowHeights[r] = getCellHeight();
        }
        int row = 0;
        int unit = 0;
        for (int i = 0; i < mRecords.size(); i++) {
            int span = spanForIndex(i);
            if (unit + span > MIXED_UNITS) {
                row++;
                unit = 0;
            }
            if (span == 1 && row < mRowHeights.length) {
                mRowHeights[row] = getSmallTileHeight();
            }
            unit += span;
        }
    }

    private int rowHeight(int row) {
        if (!isMixedTileSizesActive()) {
            return getCellHeight();
        }
        if (mRowHeights != null && row < mRowHeights.length) {
            return mRowHeights[row];
        }
        // Before the first measure (phantom positions): rows past the two
        // wide rows hold small tiles in the default packing.
        return row >= 2 ? getSmallTileHeight() : getCellHeight();
    }

    protected int getRowTop(int row) {
        if (!isMixedTileSizesActive()) {
            return (int) (row * (mCellHeight * mSquishinessFraction + mCellMarginVertical));
        }
        float top = 0;
        for (int r = 0; r < row; r++) {
            top += rowHeight(r) * mSquishinessFraction + mCellMarginVertical;
        }
        return (int) top;
    }

    protected int getColumnStart(int column) {
        return getPaddingStart() + mSidePadding
                + column *  (mCellWidth + mCellMarginHorizontal);
    }

    @Override
    public int getNumVisibleTiles() {
        return mRecords.size();
    }

    public boolean isFull() {
        return false;
    }

    /**
     * @return The maximum number of tiles this layout can hold
     */
    public int maxTiles() {
        // Each layout should be able to hold at least one tile. If there's not enough room to
        // show even 1 or there are no tiles, it probably means we are in the middle of setting
        // up.
        return Math.max(capacityForRows(mRows), 1);
    }

    @Override
    public int getTilesHeight() {
        return mLastTileBottom + getPaddingBottom();
    }

    @Override
    public void setSquishinessFraction(float squishinessFraction) {
        if (Float.isInfinite(squishinessFraction) || Float.isNaN(squishinessFraction)) {
            return;
        }
        if (Float.compare(mSquishinessFraction, squishinessFraction) == 0) {
            return;
        }
        mSquishinessFraction = squishinessFraction;
        // Row tops and tile bottoms are pixel-quantized; if this frame lands
        // on the same pixel step as the last, relayouting every tile is
        // pure frame cost on a low-end GPU/CPU.
        int step = (int) (mCellHeight * squishinessFraction);
        if (step == mLastSquishStep && squishinessFraction != 0f
                && squishinessFraction != 1f) {
            return;
        }
        mLastSquishStep = step;
        layoutTileRecords(mRecords.size(), false /* forLayout */);

        for (TileRecord record : mRecords) {
            if (record.tileView instanceof HeightOverrideable) {
                ((HeightOverrideable) record.tileView).setSquishinessFraction(mSquishinessFraction);
            }
        }
    }

    public int getResourceColumns() {
        int columns = getResources().getInteger(NUM_COLUMNS_ID);
        return TileUtils.getQSColumnsCount(mContext, columns);
    }

    @Override
    public void updateSettings() {
        updateResources();
    }
}
