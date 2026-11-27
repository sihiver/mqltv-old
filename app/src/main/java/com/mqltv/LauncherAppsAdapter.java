package com.mqltv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class LauncherAppsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    public static final int VIEW_TYPE_APP = 0;
    public static final int VIEW_TYPE_LIBRARY = 1;

    public interface Listener {
        void onAppClicked(LauncherAppEntry entry);
        void onAppLongPressed(LauncherAppEntry entry, int position, View cardView);
        void onAddClicked();
        default boolean onTileKey(int position, int keyCode, android.view.KeyEvent event) { return false; }
        default void onAppFocused(LauncherAppEntry entry, int position, View cardView) {}
        default void onLibraryClicked() {}
        default void onLibraryFocused(View view) {}
        default void onLibraryUp() {}
        default void onFocusLibraryRequested() {}
        default void onAppUp(int position) {}
    }

    private final List<LauncherAppEntry> items = new ArrayList<>();
    private final Listener listener;

    private String movingKey = null;
    private boolean dockEditing = false;
    private int dockEditSlot = -1;
    private String dockEditAppKey = null;
    private boolean revealAfterPlaceholder = false;

    public LauncherAppsAdapter(Listener listener) {
        this.listener = listener;
        setHasStableIds(true);
    }

    public int getAppsCount() {
        return items.size();
    }

    public LauncherAppEntry getEntryAt(int position) {
        if (position < 0 || position >= items.size()) return null;
        return items.get(position);
    }

    public List<LauncherAppEntry> getItemsSnapshot() {
        return new ArrayList<>(items);
    }

    public String keyAt(int position) {
        if (position < 0 || position >= items.size()) return null;
        LauncherAppEntry e = items.get(position);
        if (e == null) return null;
        if (e.isLiveTv) return "__livetv__";
        return e.component != null ? e.component.flattenToString() : null;
    }

    public int positionOfKey(String key) {
        if (key == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (key.equals(keyAt(i))) return i;
        }
        return -1;
    }

    public List<String> getPinnedKeys() {
        List<String> out = new ArrayList<>();
        for (LauncherAppEntry e : items) {
            if (e != null && !e.isLiveTv && !e.isAddButton && e.component != null) {
                out.add(e.component.flattenToString());
            }
        }
        return out;
    }

    public void move(int from, int to) {
        if (from < 1 || to < 1 || from >= items.size() || to >= items.size() || from == to) return;
        LauncherAppEntry item = items.remove(from);
        items.add(to, item);
        notifyItemMoved(from, to);

        boolean fromRow1 = from < 4;
        boolean toRow1 = to < 4;
        if (fromRow1 != toRow1) {
            notifyItemChanged(to);
            int borderItem = from < to ? 3 : 4;
            notifyItemChanged(borderItem);
        }
    }

    public LauncherAppEntry removeItem(int position) {
        if (position < 1 || position >= items.size()) return null;
        LauncherAppEntry removed = items.remove(position);
        notifyItemRemoved(position);
        if (position <= 3 && items.size() >= 4) {
            notifyItemChanged(3);
        }
        return removed;
    }

    public void swap(int posA, int posB) {
        if (posA < 1 || posB < 1 || posA >= items.size() || posB >= items.size() || posA == posB) return;
        LauncherAppEntry tmp = items.get(posA);
        items.set(posA, items.get(posB));
        items.set(posB, tmp);
        notifyItemChanged(posA);
        notifyItemChanged(posB);
    }

    @SuppressLint("NotifyDataSetChanged")
    public void setEditVisualState(String movingKey, boolean dockEditing, int dockEditSlot, String dockEditAppKey) {
        this.movingKey = movingKey;
        this.dockEditing = dockEditing;
        this.dockEditSlot = dockEditSlot;
        this.dockEditAppKey = dockEditAppKey;
        notifyDataSetChanged();
    }

    private float tileAlpha(int position) {
        if (position == 0) {
            if (movingKey != null || dockEditing) return 0.45f;
            return 1f;
        }
        String k = keyAt(position);
        if (movingKey != null) {
            return movingKey.equals(k) ? 1f : 0.45f;
        }
        if (dockEditing) {
            if (dockEditSlot >= 0 && position < 4 && position != dockEditSlot) {
                return 0.45f;
            }
            if (dockEditAppKey != null && position >= 4 && !dockEditAppKey.equals(k)) {
                return 0.45f;
            }
        }
        return 1f;
    }

    public boolean isLibraryAt(int position) {
        return position >= items.size();
    }

    @Override
    public int getItemCount() {
        return items.isEmpty() ? 0 : items.size() + 1;
    }

    @Override
    public int getItemViewType(int position) {
        return isLibraryAt(position) ? VIEW_TYPE_LIBRARY : VIEW_TYPE_APP;
    }

    @Override
    public long getItemId(int position) {
        if (isLibraryAt(position)) {
            return "__library__".hashCode();
        }
        LauncherAppEntry e = getEntryAt(position);
        if (e == null) return RecyclerView.NO_ID;
        if (e.isLoadingPlaceholder) return (e.label != null ? e.label : "__loading_" + position).hashCode();
        if (e.isLiveTv) return "__livetv__".hashCode();
        if (e.isAddButton) return "__add__".hashCode();
        if (e.component != null) return e.component.flattenToString().hashCode();
        return e.label != null ? e.label.hashCode() : position;
    }

    @SuppressLint("NotifyDataSetChanged")
    public boolean submit(List<LauncherAppEntry> list) {
        if (list == null) list = new ArrayList<>();
        
        // Prevent flicker, bounce, and focus loss if the app list is structurally identical
        boolean same = items.size() == list.size();
        if (same) {
            for (int i = 0; i < items.size(); i++) {
                LauncherAppEntry oldItem = items.get(i);
                LauncherAppEntry newItem = list.get(i);
                String oldLabel = (oldItem != null && oldItem.label != null) ? oldItem.label : "";
                String newLabel = (newItem != null && newItem.label != null) ? newItem.label : "";
                boolean oldLive = oldItem != null && oldItem.isLiveTv;
                boolean newLive = newItem != null && newItem.isLiveTv;
                boolean oldAdd = oldItem != null && oldItem.isAddButton;
                boolean newAdd = newItem != null && newItem.isAddButton;
                boolean oldLoad = oldItem != null && oldItem.isLoadingPlaceholder;
                boolean newLoad = newItem != null && newItem.isLoadingPlaceholder;
                String oldComp = (oldItem != null && oldItem.component != null) ? oldItem.component.flattenToString() : "";
                String newComp = (newItem != null && newItem.component != null) ? newItem.component.flattenToString() : "";
                if (!oldLabel.equals(newLabel) || oldLive != newLive || oldAdd != newAdd || oldLoad != newLoad || !oldComp.equals(newComp)) {
                    same = false;
                    break;
                }
            }
        }
        if (same) {
            return false;
        }

        boolean hadPlaceholders = false;
        for (LauncherAppEntry oldItem : items) {
            if (oldItem != null && oldItem.isLoadingPlaceholder) {
                hadPlaceholders = true;
                break;
            }
        }
        boolean hasPlaceholders = false;
        for (LauncherAppEntry newItem : list) {
            if (newItem != null && newItem.isLoadingPlaceholder) {
                hasPlaceholders = true;
                break;
            }
        }
        revealAfterPlaceholder = hadPlaceholders && !hasPlaceholders;
        if (revealAfterPlaceholder) {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    () -> revealAfterPlaceholder = false, 450);
        }

        items.clear();
        items.addAll(list);
        notifyDataSetChanged();
        return true;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        if (viewType == VIEW_TYPE_LIBRARY) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.row_app_library, parent, false);
            return new LibraryVH(v);
        }
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_launcher_app, parent, false);
        return new VH(v);
    }

    @SuppressLint("SetTextI18n")
    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder rawHolder, int position) {
        if (getItemViewType(position) == VIEW_TYPE_LIBRARY) {
            LibraryVH holder = (LibraryVH) rawHolder;
            if (holder.btnLibrary != null) {
                holder.btnLibrary.setOnClickListener(v -> {
                    if (listener != null) listener.onLibraryClicked();
                });
                holder.btnLibrary.setOnFocusChangeListener((v, hasFocus) -> {
                    float density = v.getResources().getDisplayMetrics().density;
                    float s = hasFocus ? 1.08f : 1.0f;
                    float z = hasFocus ? 6 * density : 0f;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        v.animate().scaleX(s).scaleY(s).translationZ(z).setDuration(160).start();
                    } else {
                        v.animate().scaleX(s).scaleY(s).setDuration(160).start();
                    }
                    if (hasFocus && listener != null) {
                        listener.onLibraryFocused(v);
                    }
                    if (v instanceof TextView) {
                        int tintColor = hasFocus ? 0xFF111111 : 0xFFFFFFFF;
                        for (Drawable d : ((TextView) v).getCompoundDrawables()) {
                            if (d != null) {
                                androidx.core.graphics.drawable.DrawableCompat.setTint(d.mutate(), tintColor);
                            }
                        }
                    }
                });
                holder.btnLibrary.setOnKeyListener((v, keyCode, event) -> {
                    if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
                    if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) {
                        if (listener != null) listener.onLibraryUp();
                        return true;
                    }
                    return keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                            || keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                            || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
                });
            }
            return;
        }

        VH holder = (VH) rawHolder;
        LauncherAppEntry e = items.get(position);
        Context ctx = holder.itemView.getContext();
        View targetCard = holder.tile != null ? holder.tile : holder.itemView;
        boolean isRow1 = position < 4;

        if (e.isLoadingPlaceholder) {
            holder.itemView.animate().cancel();
            holder.itemView.setScaleX(1f);
            holder.itemView.setScaleY(1f);
            holder.itemView.setAlpha(0.90f);
            holder.itemView.setFocusable(false);
            holder.itemView.setFocusableInTouchMode(false);
            holder.itemView.setClickable(false);
            holder.itemView.setLongClickable(false);
            holder.itemView.setOnClickListener(null);
            holder.itemView.setOnLongClickListener(null);
            holder.itemView.setOnFocusChangeListener(null);
            holder.itemView.setOnKeyListener(null);

            if (holder.banner != null) holder.banner.setVisibility(View.GONE);
            if (holder.contentGroup != null) holder.contentGroup.setVisibility(View.GONE);
            if (holder.centerIcon != null) holder.centerIcon.setVisibility(View.GONE);
            if (holder.bottomTitle != null) holder.bottomTitle.setVisibility(View.GONE);
            if (holder.loadingSpinner != null) holder.loadingSpinner.setVisibility(View.VISIBLE);

            targetCard.setBackground(createGhostBackground(ctx));
            if (targetCard instanceof android.widget.FrameLayout) {
                ((android.widget.FrameLayout) targetCard).setForeground(null);
            }
            return;
        }

        holder.itemView.setFocusable(true);
        holder.itemView.setFocusableInTouchMode(true);
        holder.itemView.setClickable(true);
        holder.itemView.setLongClickable(true);
        if (holder.loadingSpinner != null) holder.loadingSpinner.setVisibility(View.GONE);

        if (holder.icon != null) holder.icon.setContentDescription(e.label);
        if (holder.title != null) holder.title.setText(e.label);

        int bannerRadiusPx = dp(ctx, 16);
        int bannerStrokePx = dp(ctx, 1);
        int bannerStrokeColor = 0x30FFFFFF;

        if (isRow1) {
            // Row 1: Title besar di atas, tanpa bottom title
            if (holder.bottomTitle != null) {
                holder.bottomTitle.setVisibility(View.GONE);
            }
            if (holder.centerIcon != null) {
                holder.centerIcon.setVisibility(View.GONE);
            }

            if (e.isLiveTv) {
                if (holder.banner != null) {
                    holder.banner.setScaleType(ImageView.ScaleType.FIT_XY);
                    Drawable roundedMql = RoundedBannerDrawable.fromResource(
                            ctx, R.drawable.mqltv_banner, bannerRadiusPx, bannerStrokePx, bannerStrokeColor);
                    if (roundedMql != null) {
                        holder.banner.setImageDrawable(roundedMql);
                    } else {
                        holder.banner.setImageResource(R.drawable.mqltv_banner);
                    }
                    holder.banner.setVisibility(View.VISIBLE);
                }
                if (holder.contentGroup != null) {
                    holder.contentGroup.setVisibility(View.GONE);
                }
                targetCard.setBackground(null);
            } else if (e.banner != null) {
                if (holder.banner != null) {
                    holder.banner.setScaleType(ImageView.ScaleType.FIT_XY);
                    holder.banner.setImageDrawable(RoundedBannerDrawable.wrapDrawable(
                            e.banner, bannerRadiusPx, bannerStrokePx, bannerStrokeColor));
                    holder.banner.setVisibility(View.VISIBLE);
                }
                if (holder.contentGroup != null) holder.contentGroup.setVisibility(View.GONE);
                targetCard.setBackground(null);
            } else {
                if (holder.banner != null) holder.banner.setVisibility(View.GONE);
                if (holder.contentGroup != null) holder.contentGroup.setVisibility(View.VISIBLE);
                if (holder.icon != null) {
                    holder.icon.setImageDrawable(e.icon);
                    holder.icon.clearColorFilter();
                }
                if (holder.title != null) {
                    holder.title.setText(e.label);
                    holder.title.setTextColor(Color.WHITE);
                }
                if (holder.subtitle != null) {
                    holder.subtitle.setVisibility(View.GONE);
                }
                targetCard.setBackground(createTileBackground(ctx, colorFromEntry(e)));
            }
        } else {
            // Row 2+: Title pindah ke bawah app dengan posisi center font di kecilkan
            if (holder.bottomTitle != null) {
                holder.bottomTitle.setVisibility(View.VISIBLE);
                holder.bottomTitle.setText(e.isAddButton ? "Tambah" : (e.label != null ? e.label : ""));
                holder.bottomTitle.setTextColor(0xB3FFFFFF);
            }
            if (holder.contentGroup != null) {
                holder.contentGroup.setVisibility(View.GONE);
            }

            if (e.isAddButton) {
                if (holder.banner != null) holder.banner.setVisibility(View.GONE);
                if (holder.centerIcon != null) {
                    holder.centerIcon.setVisibility(View.VISIBLE);
                    holder.centerIcon.setImageResource(android.R.drawable.ic_input_add);
                    holder.centerIcon.setColorFilter(Color.WHITE);
                }
                targetCard.setBackground(createTileBackground(ctx, 0xFF4D5B6A));
            } else if (e.isLiveTv) {
                if (holder.centerIcon != null) holder.centerIcon.setVisibility(View.GONE);
                if (holder.banner != null) {
                    holder.banner.setScaleType(ImageView.ScaleType.FIT_XY);
                    Drawable roundedMql = RoundedBannerDrawable.fromResource(
                            ctx, R.drawable.mqltv_banner, bannerRadiusPx, bannerStrokePx, bannerStrokeColor);
                    if (roundedMql != null) {
                        holder.banner.setImageDrawable(roundedMql);
                    } else {
                        holder.banner.setImageResource(R.drawable.mqltv_banner);
                    }
                    holder.banner.setVisibility(View.VISIBLE);
                }
                targetCard.setBackground(null);
            } else if (e.banner != null) {
                if (holder.centerIcon != null) holder.centerIcon.setVisibility(View.GONE);
                if (holder.banner != null) {
                    holder.banner.setScaleType(ImageView.ScaleType.FIT_XY);
                    holder.banner.setImageDrawable(RoundedBannerDrawable.wrapDrawable(
                            e.banner, bannerRadiusPx, bannerStrokePx, bannerStrokeColor));
                    holder.banner.setVisibility(View.VISIBLE);
                }
                targetCard.setBackground(null);
            } else {
                if (holder.banner != null) holder.banner.setVisibility(View.GONE);
                if (holder.centerIcon != null) {
                    holder.centerIcon.setVisibility(View.VISIBLE);
                    holder.centerIcon.setImageDrawable(e.icon);
                    holder.centerIcon.clearColorFilter();
                }
                targetCard.setBackground(createTileBackground(ctx, colorFromEntry(e)));
            }
        }

        if (targetCard instanceof android.widget.FrameLayout) {
            ((android.widget.FrameLayout) targetCard).setForeground(createTileForeground(ctx));
        }

        holder.itemView.animate().cancel();
        if (revealAfterPlaceholder && position > 0) {
            holder.itemView.setAlpha(0f);
            holder.itemView.setScaleX(0.96f);
            holder.itemView.setScaleY(0.96f);
            holder.itemView.animate()
                    .alpha(tileAlpha(position))
                    .scaleX(1f)
                    .scaleY(1f)
                    .setStartDelay(Math.min(position * 30L, 180L))
                    .setDuration(220)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.3f))
                    .start();
        } else {
            holder.itemView.setScaleX(1f);
            holder.itemView.setScaleY(1f);
            holder.itemView.setAlpha(tileAlpha(position));
        }

        holder.itemView.setOnClickListener(v -> {
            if (e.isAddButton) {
                if (listener != null) listener.onAddClicked();
            } else {
                if (listener != null) listener.onAppClicked(e);
            }
        });

        holder.itemView.setOnLongClickListener(v -> {
            if (e.isAddButton || e.isLiveTv) return true;
            int pos = holder.getBindingAdapterPosition();
            if (pos == RecyclerView.NO_POSITION) pos = position;
            if (listener != null) listener.onAppLongPressed(e, pos, targetCard);
            return true;
        });

        holder.itemView.setOnFocusChangeListener((v, hasFocus) -> {
            float s = hasFocus ? 1.10f : 1.0f;
            float z = hasFocus ? 14f : 0f;
            View animTarget = holder.tile != null ? holder.tile : v;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                animTarget.animate().scaleX(s).scaleY(s).translationZ(z).setDuration(160)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f)).start();
            } else {
                animTarget.animate().scaleX(s).scaleY(s).setDuration(160)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f)).start();
            }
            if (holder.bottomTitle != null) {
                holder.bottomTitle.setTextColor(hasFocus ? 0xFFFFFFFF : 0xB3FFFFFF);
                holder.bottomTitle.setSelected(hasFocus);
            }

            if (hasFocus && listener != null) {
                int pos = holder.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) {
                    listener.onAppFocused(e, pos, animTarget);
                }
            }
        });

        holder.itemView.setOnKeyListener((v, keyCode, event) -> {
            int pos = holder.getBindingAdapterPosition();
            if (pos == RecyclerView.NO_POSITION) return false;
            if (listener != null && listener.onTileKey(pos, keyCode, event)) {
                return true;
            }
            if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP && pos < 4) {
                if (listener != null) {
                    listener.onAppUp(pos);
                    return true;
                }
            }
            int count = items.size();
            int lastRowStart = ((count - 1) / 4) * 4;
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN && pos >= lastRowStart) {
                if (listener != null) listener.onFocusLibraryRequested();
                return true;
            }
            return false;
        });
    }

    static class LibraryVH extends RecyclerView.ViewHolder {
        final View btnLibrary;

        LibraryVH(@NonNull View itemView) {
            super(itemView);
            btnLibrary = itemView.findViewById(R.id.btnLibrary);
        }
    }

    static class VH extends RecyclerView.ViewHolder {
        final View tile;
        final ImageView icon;
        final TextView title;
        final TextView subtitle;
        final ImageView banner;
        final View contentGroup;
        final ImageView centerIcon;
        final TextView bottomTitle;
        final android.widget.ProgressBar loadingSpinner;

        VH(@NonNull View itemView) {
            super(itemView);
            tile = itemView.findViewById(R.id.launcher_app_tile);
            icon = itemView.findViewById(R.id.launcher_app_icon);
            title = itemView.findViewById(R.id.launcher_app_title);
            subtitle = itemView.findViewById(R.id.launcher_app_subtitle);
            banner = itemView.findViewById(R.id.launcher_app_banner);
            contentGroup = itemView.findViewById(R.id.launcher_app_content);
            centerIcon = itemView.findViewById(R.id.launcher_app_center_icon);
            bottomTitle = itemView.findViewById(R.id.launcher_app_bottom_title);
            loadingSpinner = itemView.findViewById(R.id.launcher_app_loading);
            if (loadingSpinner != null && loadingSpinner.getIndeterminateDrawable() != null) {
                loadingSpinner.getIndeterminateDrawable().mutate()
                        .setColorFilter(0xB3FFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                final int radius = dp(itemView.getContext(), 16);
                ViewOutlineProvider roundOutline = new ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, Outline outline) {
                        if (view.getWidth() > 0 && view.getHeight() > 0) {
                            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                        } else {
                            outline.setEmpty();
                        }
                    }
                };
                if (tile != null) {
                    tile.setOutlineProvider(roundOutline);
                    tile.setClipToOutline(true);
                }

                if (banner != null) {
                    banner.setOutlineProvider(roundOutline);
                    banner.setClipToOutline(true);
                }

                final int iconRadius = dp(itemView.getContext(), 10);
                ViewOutlineProvider iconOutline = new ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, Outline outline) {
                        if (view.getWidth() > 0 && view.getHeight() > 0) {
                            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), iconRadius);
                        } else {
                            outline.setEmpty();
                        }
                    }
                };
                if (icon != null) {
                    icon.setOutlineProvider(iconOutline);
                    icon.setClipToOutline(true);
                }
                if (centerIcon != null) {
                    centerIcon.setOutlineProvider(iconOutline);
                    centerIcon.setClipToOutline(true);
                }
            }
        }
    }

    private static Drawable createGhostBackground(Context ctx) {
        int radius = dp(ctx, 16);
        GradientDrawable ghost = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x551F2633, 0x4012161E});
        ghost.setCornerRadius(radius);
        ghost.setStroke(dp(ctx, 1), 0x26FFFFFF);
        return ghost;
    }

    private static Drawable createTileBackground(Context ctx, int baseColor) {
        int radius = dp(ctx, 16);
        int darkTop = blend(0xFF242F40, baseColor, 0.25f);
        int darkBottom = blend(0xFF131924, baseColor, 0.15f);
        GradientDrawable normal = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{darkTop, darkBottom});
        normal.setCornerRadius(radius);
        normal.setStroke(dp(ctx, 1), 0x30FFFFFF);
        return normal;
    }

    private static Drawable createTileForeground(Context ctx) {
        return new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);
    }

    private static int blend(int bg, int fg, float ratio) {
        int r = (int) (Color.red(bg) * (1f - ratio) + Color.red(fg) * ratio);
        int g = (int) (Color.green(bg) * (1f - ratio) + Color.green(fg) * ratio);
        int b = (int) (Color.blue(bg) * (1f - ratio) + Color.blue(fg) * ratio);
        return Color.rgb(Math.max(0, Math.min(255, r)), Math.max(0, Math.min(255, g)), Math.max(0, Math.min(255, b)));
    }

    public static int colorFromEntry(LauncherAppEntry e) {
        if (e != null && e.isLiveTv) {
            return 0xFF00D2FF; // Glowing Cyan accent from MQL TV banner
        }
        if (e != null && e.isAddButton) {
            return 0xFF3B82F6; // Clean blue
        }
        if (e != null && e.label != null) {
            String lbl = e.label.toLowerCase(java.util.Locale.ROOT);
            if (lbl.contains("youtube") || lbl.contains("smarttube") || lbl.contains("netflix")) {
                return 0xFFEF4444; // Red
            } else if (lbl.contains("spotify") || lbl.contains("music") || lbl.contains("audio") || lbl.contains("radio")) {
                return 0xFF10B981; // Green
            } else if (lbl.contains("disney") || lbl.contains("prime") || lbl.contains("vidio")) {
                return 0xFF0284C7; // Blue
            } else if (lbl.contains("game") || lbl.contains("play")) {
                return 0xFFF59E0B; // Amber
            }
        }
        String key = null;
        if (e != null && e.component != null) {
            key = e.component.getPackageName();
        }
        if (key == null) key = e != null ? e.label : "app";
        return colorFromString(key);
    }

    private static boolean isColorDark(int color) {
        double darkness = 1 - (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255;
        return darkness >= 0.45;
    }

    private static int colorFromString(String s) {
        int h = s != null ? s.hashCode() : 0;
        float hue = (h & 0xFFFF) % 360f;
        float[] hsv = new float[] { hue, 0.55f, 0.92f };
        return Color.HSVToColor(hsv);
    }

    private static int lighten(int color) {
        int r = Color.red(color);
        int g = Color.green(color);
        int b = Color.blue(color);
        r = clamp((int) (r + (255 - r) * (float) 0.1));
        g = clamp((int) (g + (255 - g) * (float) 0.1));
        b = clamp((int) (b + (255 - b) * (float) 0.1));
        return Color.rgb(r, g, b);
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    private static int dp(Context ctx, int dp) {
        float d = ctx.getResources().getDisplayMetrics().density;
        return Math.round(dp * d);
    }

    private static String resolveSubtitle(Context ctx, LauncherAppEntry e) {
        if (e != null && e.customSubtitle != null) return e.customSubtitle;
        if (e == null || e.component == null) return null;
        String pkg = e.component.getPackageName();

        PackageManager pm = ctx.getPackageManager();
        String installer = null;
        try {
            installer = pm.getInstallerPackageName(pkg);
        } catch (Exception ignored) {
        }
        if (installer == null || installer.trim().isEmpty()) return null;

        // Prefer showing a friendly store/app label (e.g. "Google Play").
        try {
            ApplicationInfo ai = pm.getApplicationInfo(installer, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            return label.toString();
        } catch (Exception ignored) {
            return installer;
        }
    }
}
