/* kiTavern: EXPERIMENTAL Chromium native selection-handle scroll bridge.
 * Wrapper-only runtime injection. SillyTavern assets are never modified.
 * Native Android selection handles remain owned by Chromium.
 * Native range updates are preserved; a guarded re-grab recovery repairs
 * the fixed DOM endpoint only if Chromium moves it incorrectly.
 *
 * One selection system: Chromium's. The native side assists a handle drag
 * only when begin() below confirms, at grab time, that the live selection is
 * page text inside one scroll region (#chat, or a settings/drawer panel) or
 * text selected inside a text field. It then keeps the handle inside that
 * region (above the keyboard) and scrolls it at the edges: fast in #chat,
 * gently everywhere else. Anything else stays fully native.
 */
(function () {
    'use strict';
    var chat = document.getElementById('chat');
    if (!chat || !window.STSelectionBridge) return 'not SillyTavern chat';
    if (window.__kiTavernHandleBridgeInstalled) {
        window.__kiTavernSelectionReport && window.__kiTavernSelectionReport();
        return 'already installed';
    }
    window.__kiTavernHandleBridgeInstalled = true;
    var style = document.getElementById('__kiTavernNativeSelectionBoundaries');
    if (!style) {
        style = document.createElement('style');
        style.id = '__kiTavernNativeSelectionBoundaries';
        (document.head || document.documentElement).appendChild(style);
    }
    style.textContent = [
        // Make gap/hit-test targets inside messages selectable too. Do not
        // impose user-select on settings, extensions, or the composer.
        '#chat, #chat .mes, #chat .mes_block, #chat .mes_text,',
        '#chat .mes_text *, #chat .mes_reasoning {',
        ' -webkit-user-select:text!important; user-select:text!important; }',
        // Keep message controls out of the text-selection path.
        '#chat .mes_buttons, #chat .mes_buttons *,',
        '#chat .mesAvatarWrapper, #chat .mesAvatarWrapper *,',
        '#chat .mes_edit_buttons, #chat .mes_edit_buttons * {',
        ' -webkit-user-select:none!important; user-select:none!important; }',
        // Temporary hit-test shielding only while dragging a *chat* handle.
        'body.st-handle-dragging #form_sheld,',
        'body.st-handle-dragging #top-bar,',
        'body.st-handle-dragging #top-settings-holder,',
        'body.st-handle-dragging #chat .mes_buttons,',
        'body.st-handle-dragging #chat .mesAvatarWrapper,',
        'body.st-handle-dragging #chat .ch_name {',
        ' pointer-events:none!important; }'
    ].join('\n');

    var subpixelRemainder = 0;
    var lastReportTime = 0;
    // True while Chromium natively drags a handle of an unassisted selection.
    var nativeHandleActive = false;
    // The scroll region of the assisted drag in progress (#chat or a panel),
    // and the region of the current selection used for geometry reports.
    var activeRegion = null;
    var lastTouchY = NaN; // the finger, while a hold-and-drag reaches the page as touches
    // Where the selection's moving end last was while inside the chat (CSS y).
    var lastChatFocusY = NaN;
    function noteChatFocus(s) {
        if (!hasPageSelection(s) || !inChat(s.anchorNode)) {
            if (!hasPageSelection(s)) lastChatFocusY = NaN;
            return;
        }
        if (!inChat(s.focusNode)) return;
        try {
            var r = document.createRange();
            r.setStart(s.focusNode, s.focusOffset);
            r.collapse(true);
            var rect = r.getBoundingClientRect();
            if (rect && (rect.top || rect.bottom)) lastChatFocusY = (rect.top + rect.bottom) / 2;
        } catch (_) { }
    }
    var reportRegion = null;
    var activeIsField = false;
    // Long-press drag (press a word and drag without lifting): the selection
    // must have been made by the current touch, never an older one.
    var longPressActive = false;
    var longPressWord = null;
    var lastTouchStart = -Infinity;
    var lastSelectionChange = -Infinity;
    var touchStartX = NaN, touchStartY = NaN, touchMovedEarly = false;
    // The dropdown whose text a drag started in, until the drag leaves it.
    var dropdownDrag = null;
    // Hold-and-drag from a dropdown: the page drives the selection itself.
    var pageDrivenDropdown = null;
    // Hold-and-drag in the chat begun while the keyboard was up: the page
    // drives the selection itself (see chatDriveTo). Holds the long-pressed word.
    var pageDrivenChat = null;

    function inNode(root, node) {
        return !!(root && node && (node === root || root.contains(node)));
    }
    function inChat(node) { return inNode(chat, node); }
    function inRegion(node) { return inNode(activeRegion, node); }
    function scrollsY(el) {
        return el.scrollHeight > el.clientHeight + 1 &&
            /(auto|scroll|overlay)/.test(getComputedStyle(el).overflowY);
    }
    // Page text selected inside one scroll region. Selections in text fields
    // are reported collapsed by Chromium and are never assisted.
    // Nearest scroll box holding a node (never the chat shell or an editor).
    function scrollerOf(node) {
        var n = node && (node.nodeType === 1 ? node : node.parentElement);
        var shell = document.getElementById('sheld');
        for (; n && n !== document.body && n !== document.documentElement; n = n.parentElement) {
            if (n.isContentEditable || n === shell) return null;
            // A text box's stand-in copy is never a region of its own here:
            // the panel around it stays the region.
            if (n.classList && n.classList.contains('__ktFieldMirror')) continue;
            if (scrollsY(n)) return n;
        }
        return null;
    }
    // movingEnd: the DOM end whose handle is being dragged, when known.
    function selectionRegion(s, movingEnd) {
        if (!s || s.rangeCount !== 1 || s.isCollapsed) return null;
        var anchorInChat = inChat(s.anchorNode), focusInChat = inChat(s.focusNode);
        if (anchorInChat && focusInChat) return chat;
        // Half in the chat: the chat backstop below handles it (unchanged).
        if (anchorInChat || focusInChat) return null;
        var range = s.getRangeAt(0);
        var shared = scrollerOf(range.commonAncestorContainer);
        if (shared) return shared;
        // The ends sit in different boxes, e.g. a panel's header or menu text
        // and its scrolling list: use the box of the end being moved.
        var moving = movingEnd || s.focusNode;
        var fixed = moving === range.startContainer ? range.endContainer : range.startContainer;
        return scrollerOf(moving) || scrollerOf(fixed);
    }
    // A text field (textarea/input) holding a non-empty selection. Chromium
    // reports those to getSelection() as collapsed, so ask the field.
    function activeFieldSelection() {
        var el = document.activeElement;
        if (!el || (el.tagName !== 'TEXTAREA' && el.tagName !== 'INPUT')) return null;
        try {
            if (typeof el.selectionStart !== 'number' ||
                el.selectionStart === el.selectionEnd) return null;
        } catch (_) { return null; }
        return el;
    }
    // Dropdowns only. The chosen option's text in a <select> is drawn inside
    // the control, and a selection of it is not reported to the page as one.
    // So when no ordinary selection exists, look at what lies at the point
    // itself (just above a grabbed marker, or where the finger long-pressed)
    // and treat a <select> there like a text field: clamp and scroll its panel.
    function dropdownAt(x, y, offsets) {
        if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
        var el = document.activeElement;
        // Insertion handles belong to a focused text field, never a dropdown.
        if (el && (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT' || el.isContentEditable)) {
            return null;
        }
        for (var i = 0; i < offsets.length; i++) {
            var hit = document.elementFromPoint(x, y - offsets[i]);
            var dropdown = hit && hit.closest ? hit.closest('select') : null;
            if (dropdown) return dropdown;
        }
        return null;
    }
    // A selection inside a dropdown can never grow past the dropdown, and
    // Chromium scrolls it back into view whenever the panel scrolls it away:
    // the marker then jitters at the edge. So once the drag leaves the
    // dropdown, or the panel has to scroll, swap it for an ordinary page
    // selection that starts at the dropdown and runs to the point (keeping the
    // dropdown inside it). Chromium then extends that like any panel selection.
    function leaveDropdown(down, x, y) {
        var dropdown = dropdownDrag;
        dropdownDrag = null;
        selectFromDropdown(dropdown, down, x, y);
    }
    // down: true = from the dropdown downwards, false = upwards, null = just
    // the dropdown itself (the finger is still over it).
    function selectFromDropdown(dropdown, down, x, y) {
        if (!dropdown || !dropdown.isConnected || !dropdown.parentNode) return;
        var parent = dropdown.parentNode;
        var index = Array.prototype.indexOf.call(parent.childNodes, dropdown);
        if (down === null) {
            try { window.getSelection().setBaseAndExtent(parent, index, parent, index + 1); } catch (_) { }
            return;
        }
        var baseOffset = down ? index : index + 1;
        var extent = null;
        if (Number.isFinite(x) && Number.isFinite(y) && document.caretRangeFromPoint) {
            var caret = document.caretRangeFromPoint(x, y);
            if (caret && inRegion(caret.startContainer) && caret.startContainer !== dropdown &&
                    !dropdown.contains(caret.startContainer)) {
                extent = {node: caret.startContainer, offset: caret.startOffset};
            }
        }
        // The far end must lie beyond the dropdown, in the drag direction.
        if (!extent || (down ? positionCmp(extent.node, extent.offset, parent, index + 1) < 0
                             : positionCmp(extent.node, extent.offset, parent, index) > 0)) {
            extent = {node: parent, offset: down ? index + 1 : index};
        }
        try {
            window.getSelection().setBaseAndExtent(parent, baseOffset, extent.node, extent.offset);
        } catch (_) { }
    }
    // Called by the native side for every move of a page-driven drag (and
    // after each scroll step), with the clamped finger point.
    window.__stDropdownDragTo = function (x, y) {
        if (pageDrivenChat) { chatDriveTo(x, y); return; }
        var dropdown = pageDrivenDropdown;
        if (!dropdown || !Number.isFinite(x) || !Number.isFinite(y)) return;
        var r = dropdown.getBoundingClientRect();
        selectFromDropdown(dropdown, y > r.bottom ? true : (y < r.top ? false : null), x, y);
    };
    function trackDropdownPoint(x, y) {
        if (!dropdownDrag || !Number.isFinite(y)) return;
        var r = dropdownDrag.getBoundingClientRect();
        if (y > r.bottom + 4) leaveDropdown(true, x, y);
        else if (y < r.top - 4) leaveDropdown(false, x, y);
    }
    // The field itself when its text scrolls, else the box that scrolls it.
    function fieldRegion(field) {
        if (field.tagName === 'TEXTAREA' && field.scrollHeight > field.clientHeight + 1) {
            return field;
        }
        for (var n = field.parentElement; n && n !== document.body &&
                n !== document.documentElement; n = n.parentElement) {
            if (scrollsY(n)) return n;
        }
        return null;
    }
    // Popup windows (SillyTavern's <dialog> popups): their drags use
    // Chromium's own drag-selection scroll speed, like text fields.
    function inPopup(el) {
        return !!(el && el.closest && el.closest('dialog[open]'));
    }
    function hasPageSelection(s) {
        return !!(s && s.rangeCount === 1 && !s.isCollapsed);
    }
    // A real page selection always wins over a text field that merely kept
    // its old inner selection after the user long-pressed elsewhere.
    function currentRegion(s) {
        if (hasPageSelection(s)) return selectionRegion(s);
        var field = activeFieldSelection();
        return field ? fieldRegion(field) : null;
    }
    // Bottom of what the user can see: the keyboard covers the rest.
    function keyboardTop() {
        var lift = window.__kiTavernKeyboardLift;
        var top = lift && lift.visibleBottom ? lift.visibleBottom() : innerHeight;
        return Number.isFinite(top) ? Math.min(innerHeight, top) : innerHeight;
    }
    // The part of a region that is actually on screen.
    function visibleRect(el) {
        var r = el.getBoundingClientRect();
        var box = {left: Math.max(0, r.left), top: Math.max(0, r.top),
            right: Math.min(innerWidth, r.right), bottom: Math.min(keyboardTop(), r.bottom)};
        if (el !== chat) {
            for (var p = el.parentElement; p && p !== document.body; p = p.parentElement) {
                var cs = getComputedStyle(p);
                if (cs.overflowX === 'visible' && cs.overflowY === 'visible') continue;
                var pr = p.getBoundingClientRect();
                box.left = Math.max(box.left, pr.left); box.top = Math.max(box.top, pr.top);
                box.right = Math.min(box.right, pr.right); box.bottom = Math.min(box.bottom, pr.bottom);
            }
        }
        return box;
    }
    function chatDragging() {
        return !!(document.body && document.body.classList.contains('st-handle-dragging'));
    }
    function positionCmp(a, ao, b, bo) {
        try {
            var x = document.createRange(), y = document.createRange();
            x.setStart(a, ao); x.collapse(true);
            y.setStart(b, bo); y.collapse(true);
            return x.compareBoundaryPoints(Range.START_TO_START, y);
        } catch (_) { return null; }
    }
    function report(force) {
        if (!document.getElementById('chat') || !window.STSelectionBridge) return;
        var now = performance.now();
        if (!force && now - lastReportTime < 24) return;
        lastReportTime = now;
        var s = window.getSelection();
        var fieldOnly = !hasPageSelection(s) && !!activeFieldSelection();
        var anySelection = hasPageSelection(s) || fieldOnly;
        var region = activeRegion || (anySelection ? currentRegion(s) : null);
        reportRegion = region;
        var geometry = region || chat;
        var r = visibleRect(geometry);
        // A marker held in a box that's already at its end (top or bottom):
        // let the native side take the marker a little past that edge, or a
        // push toward it could never be seen (the marker would stay pinned
        // inside the box) and the marker could never be let out.
        if (mirrorHold && mirrorHold.release && geometry === mirrorHold.mirror) {
            var outer = visibleRect(mirrorHold.panel && mirrorHold.panel.isConnected ?
                mirrorHold.panel : (mirrorRegion || chat));
            if (mirrorAtBottom(mirrorHold)) r.bottom = Math.max(r.bottom, Math.min(r.bottom + 48, outer.bottom));
            if (geometry.scrollTop <= 0.5) r.top = Math.min(r.top, Math.max(r.top - 48, outer.top));
        }
        // Convert CSS viewport positions into Android WebView coordinates on
        // the native side using innerWidth/innerHeight (not fixed dp scales).
        window.STSelectionBridge.onSelectionStateChanged(
            !!region, anySelection,
            geometry === chat && !(activeRegion ? activeIsField : fieldOnly), r.left, r.top, r.right, r.bottom,
            Math.max(1, window.innerWidth), Math.max(1, window.innerHeight),
            geometry.scrollTop > 0.5,
            geometry.scrollTop + geometry.clientHeight < geometry.scrollHeight - 0.5 &&
                !(mirrorHold && geometry === mirrorHold.mirror && mirrorAtBottom(mirrorHold))
        );
    }
    window.__kiTavernSelectionReport = function () { report(true); };

    // ---- Released over a text field ---------------------------------------
    // A page selection cannot end part-way into a textarea or input (its
    // text is inside the field), so when a drag is let go over one Chromium
    // ends the selection just before it, or drops it. Include the whole field
    // instead, as when dragging fully past it, keeping the end that did not
    // move. Selections made inside a field are left alone.
    function isTextField(el) {
        if (!el || el.nodeType !== 1) return false;
        if (el.tagName === 'TEXTAREA') return true;
        return el.tagName === 'INPUT' &&
            /^(text|search|url|email|password|number|tel)?$/i.test(el.type || '');
    }
    // The text field the drag was let go over. Not only the element right
    // under the point: something drawn on top of the field (its expand icon,
    // a wrapper) can be hit instead, and the reported point sits a little off
    // the text line (above a handle, below the finger), which can fall just
    // outside a short field. So also accept the field whose box, widened by
    // a small margin, holds the point (the nearest, if several do).
    function fieldNear(region, x, y) {
        var hit = document.elementFromPoint(x, y);
        // Let go over (or just beside) a text box's copy: the selection's end
        // is in its text, wherever Chromium put it. Never reach past the copy
        // to another box nearby (an empty one, the one being typed in, ...),
        // which used to happen when the finger was between two lines.
        if (hit && hit.closest && hit.closest('.__ktFieldMirror')) return null;
        for (var mi = 0; mi < mirrors.length; mi++) {
            var mr = mirrors[mi].mirror.getBoundingClientRect();
            if (x >= mr.left - 16 && x <= mr.right + 16 &&
                y >= mr.top - 16 && y <= mr.bottom + 16) return null;
        }
        var direct = hit && hit.closest ? hit.closest('textarea, input') : null;
        if (isTextField(direct) && inNode(region, direct) && !mirrored(direct)) return direct;
        // Let go over ordinary text (e.g. the field's title just above it):
        // the selection really ends there, so leave it.
        if (document.caretRangeFromPoint) {
            var caret = document.caretRangeFromPoint(x, y);
            var node = caret && caret.startContainer;
            if (node && node.nodeType === 3 && /\S/.test(node.nodeValue)) {
                var textRange = document.createRange();
                textRange.selectNodeContents(node);
                var rects = textRange.getClientRects();
                for (var k = 0; k < rects.length; k++) {
                    var tr = rects[k];
                    if (x >= tr.left && x <= tr.right && y >= tr.top && y <= tr.bottom) return null;
                }
            }
        }
        var margin = 16, best = null, bestDistance = Infinity;
        var fields = region.querySelectorAll ? region.querySelectorAll('textarea, input') : [];
        for (var i = 0; i < fields.length; i++) {
            var f = fields[i];
            if (!isTextField(f) || mirrored(f)) continue;
            var r = f.getBoundingClientRect();
            if (!r.width || !r.height) continue;
            if (x < r.left - margin || x > r.right + margin ||
                y < r.top - margin || y > r.bottom + margin) continue;
            var dx = x < r.left ? r.left - x : (x > r.right ? x - r.right : 0);
            var dy = y < r.top ? r.top - y : (y > r.bottom ? y - r.bottom : 0);
            var distance = dx + dy;
            if (distance < bestDistance) { best = f; bestDistance = distance; }
        }
        return best;
    }
    // A selection point parked right next to the field (where Chromium puts
    // an end that was dragged into it): just before or after the field node.
    function besideField(field, node, offset) {
        if (!node || !field.parentNode) return false;
        var parent = field.parentNode;
        var index = Array.prototype.indexOf.call(parent.childNodes, field);
        var before = positionCmp(node, offset, parent, index);
        var after = positionCmp(node, offset, parent, index + 1);
        if (before === 0 || after === 0) return true;
        // Or at the edge of the text next to it (where fixFieldBoundaries
        // moves such an end).
        if (node.nodeType !== 3) return false;
        var prev = textBeside(field, false), next = textBeside(field, true);
        return !!((prev && prev.node === node && prev.offset === offset) ||
                  (next && next.node === node && next.offset === offset));
    }
    function includeFieldAt(region, ended) {
        if (!region || !region.isConnected || !Number.isFinite(ended.x) ||
            !Number.isFinite(ended.y)) return;
        var field = fieldNear(region, ended.x, ended.y);
        if (!field || field === region || !field.parentNode) return;
        var s = window.getSelection();
        if (!s) return;
        var fixedKnown = !!(ended.node && ended.node.isConnected &&
            ended.node !== field && !field.contains(ended.node));
        // A drag that began outside the field: any selection left inside the
        // field is an old one, not this drag's.
        if (!fixedKnown && !ended.word && !hasPageSelection(s) && activeFieldSelection()) return;
        if (hasPageSelection(s) && s.containsNode(field, false)) return;
        var parent = field.parentNode;
        var index = Array.prototype.indexOf.call(parent.childNodes, field);
        // The end that did not move. Prefer the fixed end captured when the
        // drag began: after a drag upwards into the field, Chromium's anchor
        // can be the end that moved (parked beside the field), which would
        // leave the field out again. Otherwise Chromium's anchor, or, for
        // hold-and-drag, the side of the long-pressed word away from the field.
        var base = null;
        if (fixedKnown) {
            base = {node: ended.node, offset: ended.offset};
        } else if (hasPageSelection(s) && !inNode(field, s.anchorNode) &&
                   !besideField(field, s.anchorNode, s.anchorOffset)) {
            base = {node: s.anchorNode, offset: s.anchorOffset};
        } else if (ended.word && ended.word.start.node.isConnected) {
            var fieldAfter = positionCmp(ended.word.start.node, ended.word.start.offset,
                parent, index);
            base = fieldAfter !== null && fieldAfter <= 0 ? ended.word.start : ended.word.end;
        }
        if (!base || base.node === field || field.contains(base.node)) return;
        var order = positionCmp(base.node, base.offset, parent, index);
        if (order === null) return;
        try {
            s.setBaseAndExtent(base.node, base.offset, parent, order <= 0 ? index + 1 : index);
        } catch (_) { }
    }

    // endX/endY: where the drag was let go (CSS px), when the caller knows it.
    function setHandleDragging(isDragging, endX, endY) {
        subpixelRemainder = 0;
        if (!isDragging) {
            stopMirrorEdgeScroll();
            mirrorHold = null;
            // Both markers ended up in one box: hand the selection to the box.
            setTimeout(selectionIntoRealBox, 320);
        }
        var endedRegion = activeRegion;
        var ended = null;
        if (!isDragging && window.__stSelectionAnchorLock) {
            ended = window.__stSelectionAnchorLock.state();
            if (longPressActive) ended.word = longPressWord;
            if (Number.isFinite(endX) && Number.isFinite(endY)) {
                ended.x = endX;
                ended.y = endY;
            }
            window.__stSelectionAnchorLock.end(); // clears activeRegion
        }
        // Hit-test shielding is for chat drags only: in a settings panel it
        // would block the very text being selected.
        document.body && document.body.classList.toggle('st-handle-dragging',
            !!isDragging && activeRegion === chat && !activeIsField);
        report(true);
        if (!isDragging) {
            // Chromium applies the final MOVE/UP asynchronously to this call.
            if (endedRegion && ended) {
                setTimeout(function () { includeFieldAt(endedRegion, ended); }, 80);
                setTimeout(function () { includeFieldAt(endedRegion, ended); }, 240);
                setTimeout(function () { includeFieldAt(endedRegion, ended); }, 450);
            }
            setTimeout(confineChatSelection, 90);
            setTimeout(confineChatSelection, 260);
            if (endedRegion && endedRegion !== chat) {
                setTimeout(fixFieldBoundaries, 90);
                setTimeout(fixFieldBoundaries, 260);
            }
        }
    }
    window.__stSetHandleDragging = setHandleDragging;

    window.__stAutoScrollStep = function (deltaCssPixels, pointX, pointY) {
        if (window.__stSelectionAnchorLock && Number.isFinite(pointX) && Number.isFinite(pointY)) {
            window.__stSelectionAnchorLock.point(pointX, pointY);
        }
        if (!activeRegion || !Number.isFinite(deltaCssPixels) ||
            Math.abs(deltaCssPixels) > 100) return;
        if (dropdownDrag && deltaCssPixels) leaveDropdown(deltaCssPixels > 0, pointX, pointY);
        subpixelRemainder += deltaCssPixels;
        var step = Math.trunc(subpixelRemainder);
        if (step) {
            subpixelRemainder -= step;
            var heldBox = mirrorHold && activeRegion === mirrorHold.mirror ? mirrorHold : null;
            var scrollBefore = activeRegion.scrollTop;
            activeRegion.scrollTop += step;
            if (heldBox) {
                // The box is being scrolled by dragging toward its edge.
                if (activeRegion.scrollTop > scrollBefore) {
                    heldBox.scrolledDown = true;
                    heldBox.scrolledUp = false;
                } else if (activeRegion.scrollTop < scrollBefore) {
                    heldBox.scrolledUp = true;
                    heldBox.scrolledDown = false;
                    heldBox.endDown = false;
                } else if (step > 0) {
                    // Asked to scroll down and it didn't move: it's at its end,
                    // even if fractional pixels make the sums say otherwise.
                    heldBox.endDown = true;
                    heldBox.scrolledDown = true;
                }
                // It may have just reached its end: no more scroll steps
                // come after that, so check for letting the marker out now.
                mirrorPoint(pointX, pointY, true);
            }
            // New text has scrolled under the finger: extend to it.
            if (pageDrivenDropdown || pageDrivenChat) window.__stDropdownDragTo(pointX, pointY);
        }
        report(true);
    };

    // ---- Keep a selection that starts in the chat inside the chat. ---------
    // The native clamp keeps the dragged handle over #chat, but its exact
    // hit-test point depends on the WebView version, and a long-press drag is
    // not clamped at all. This is the backstop: if a selection anchored in
    // #chat extends into the composer/top bar, pull its moving end back to
    // the visible edge of the chat.
    function edgeText(root, last) {
        var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
            acceptNode: function (n) {
                if (!/\S/.test(n.nodeValue)) return NodeFilter.FILTER_SKIP;
                var p = n.parentElement;
                if (!p || p.closest('.mes_buttons, .mesAvatarWrapper, .mes_edit_buttons, ' +
                    'textarea, script, style')) return NodeFilter.FILTER_SKIP;
                return NodeFilter.FILTER_ACCEPT;
            }
        });
        if (!last) return walker.nextNode();
        var found = null, n;
        while ((n = walker.nextNode())) found = n;
        return found;
    }
    // The message at the visible top/bottom edge of #chat, found by layout
    // alone (so an overlapping drawer or popup cannot redirect it).
    function edgeMessage(atBottom, r) {
        var pick = null;
        for (var el = chat.firstElementChild; el; el = el.nextElementSibling) {
            var mr = el.getBoundingClientRect();
            if (mr.height <= 0) continue;
            if (atBottom) {
                if (mr.top < r.bottom) pick = el; else break;
            } else if (mr.bottom > r.top) {
                return el;
            }
        }
        return pick;
    }
    function chatEdgeCaret(atBottom, preferredX) {
        var r = chat.getBoundingClientRect();
        if (r.height < 20 || r.width < 20) return null;
        var xs = [preferredX, r.left + r.width / 2, r.left + 32];
        if (document.caretRangeFromPoint) {
            for (var step = 0; step < 5; step++) {
                var y = atBottom ? r.bottom - 6 - step * 14 : r.top + 6 + step * 14;
                for (var i = 0; i < xs.length; i++) {
                    if (!Number.isFinite(xs[i])) continue;
                    var x = Math.max(r.left + 4, Math.min(r.right - 4, xs[i]));
                    var c = document.caretRangeFromPoint(x, y);
                    if (c && c.startContainer !== chat && inChat(c.startContainer)) {
                        return {node: c.startContainer, offset: c.startOffset};
                    }
                }
            }
        }
        var message = edgeMessage(atBottom, r);
        var t = (message && edgeText(message, atBottom)) || edgeText(chat, atBottom);
        if (!t) return null;
        return {node: t, offset: atBottom ? t.nodeValue.length : 0};
    }
    var lastConfine = -Infinity;
    var confineTimer = 0;
    var confineQueued = false;
    function confineChatSelection() {
        var s = window.getSelection();
        if (!s || s.rangeCount !== 1 || s.isCollapsed) return;
        // Only a selection whose fixed end (the anchor; Chromium always makes
        // the dragged handle the focus) is in #chat. Selections made in the
        // settings panels are never moved into or out of the chat.
        if (!inChat(s.anchorNode) || inChat(s.focusNode)) return;
        var now = performance.now();
        if (now - lastConfine < 45) {
            if (!confineTimer) confineTimer = setTimeout(function () {
                confineTimer = 0;
                confineChatSelection();
            }, 50);
            return;
        }
        var order = positionCmp(s.focusNode, s.focusOffset, chat, 0);
        if (order === null) return;
        var lock = window.__stSelectionAnchorLock;
        // Which edge to pull back to: where the finger is, when known. Page
        // order can't tell: SillyTavern's background (#bg1) comes before the
        // chat in the page but lies behind all of it, so an end that strayed
        // onto it (e.g. into the space the keyboard just left) was pulled to
        // the TOP edge, selecting everything up to the top of the chat.
        // Best guide: where the moving end last was while still in the chat
        // (it can only have strayed past the nearer edge). Else the finger.
        var below = order > 0;
        var cr = chat.getBoundingClientRect();
        var guideY = lastChatFocusY;
        if (!Number.isFinite(guideY)) {
            guideY = lock ? lock.state().y : NaN;
            if (!Number.isFinite(guideY) || longPressActive) guideY = lastTouchY;
        }
        if (Number.isFinite(guideY)) below = guideY > cr.top + cr.height / 2;
        var target = chatEdgeCaret(below, lock ? lock.lastX() : NaN);
        if (!target) return;
        if (positionCmp(s.anchorNode, s.anchorOffset, target.node, target.offset) === 0) return;
        lastConfine = now;
        try {
            s.setBaseAndExtent(s.anchorNode, s.anchorOffset, target.node, target.offset);
        } catch (_) { }
    }
    function scheduleConfine() {
        if (confineQueued) return;
        confineQueued = true;
        requestAnimationFrame(function () {
            confineQueued = false;
            confineChatSelection();
        });
    }

    // ---- Settings: endpoints that land beside a form field. ----------------
    // A selection endpoint placed right before/after a textarea, input or
    // select gets a caret as tall as the whole field, so Chromium draws its
    // handle at the field's bottom edge: the marker "snaps down" onto the
    // field and the next grab starts from there. After a native drag ends,
    // move such an endpoint onto the neighbouring text. It never adds or
    // removes any field or text from the selection, only whitespace.
    var FIELD_SELECTOR = 'input, textarea, select, button';
    var MEDIA_SELECTOR = 'img, iframe, video, canvas, [contenteditable=""], [contenteditable="true"]';
    function meaningful(n, forward) {
        while (n && ((n.nodeType === 3 && !/\S/.test(n.nodeValue)) || n.nodeType === 8)) {
            n = forward ? n.nextSibling : n.previousSibling;
        }
        return n;
    }
    function boundaryField(n, forward) {
        for (var depth = 0; depth < 5; depth++) {
            n = meaningful(n, forward);
            if (!n || n.nodeType !== 1) return null;
            if (n.matches(FIELD_SELECTOR)) {
                // A box with a copy over it: its text is selectable in the copy.
                if (mirrored(n)) return null;
                return n.getBoundingClientRect().height > 0 ? n : null;
            }
            if (n.matches(MEDIA_SELECTOR)) {
                return n.getBoundingClientRect().height > 36 ? n : null;
            }
            n = forward ? n.firstChild : n.lastChild;
        }
        return null;
    }
    function selectableText(n) {
        if (!/\S/.test(n.nodeValue)) return false;
        var p = n.parentElement;
        if (!p || p.closest('textarea, select, option, button, script, style, noscript')) return false;
        var cs = getComputedStyle(p);
        if (cs.visibility === 'hidden' || cs.userSelect === 'none' ||
            cs.webkitUserSelect === 'none') return false;
        var range = document.createRange();
        range.selectNodeContents(n);
        var rects = range.getClientRects();
        return rects.length > 0 && rects[0].height > 0;
    }
    function textBeside(field, forward) {
        var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
        walker.currentNode = field;
        for (var i = 0; i < 300; i++) {
            var n = forward ? walker.nextNode() : walker.previousNode();
            if (!n) return null;
            if (field.contains(n) || !selectableText(n)) continue;
            var v = n.nodeValue;
            return forward ? {node: n, offset: Math.max(0, v.search(/\S/))}
                           : {node: n, offset: v.replace(/\s+$/, '').length};
        }
        return null;
    }
    function adjustEndpoint(node, offset) {
        if (!node || node.nodeType !== 1) return null;
        var before = offset > 0 ? node.childNodes[offset - 1] : null;
        var after = node.childNodes[offset] || null;
        var field = before && boundaryField(before, false);
        if (field) return textBeside(field, true);
        field = after && boundaryField(after, true);
        if (field) return textBeside(field, false);
        return null;
    }
    function fixFieldBoundaries() {
        if (nativeHandleActive || chatDragging()) return;
        var s = window.getSelection();
        if (!s || s.rangeCount !== 1 || s.isCollapsed) return;
        if (inChat(s.anchorNode) && inChat(s.focusNode)) return;
        var a = adjustEndpoint(s.anchorNode, s.anchorOffset);
        var f = adjustEndpoint(s.focusNode, s.focusOffset);
        if (!a && !f) return;
        var na = a || {node: s.anchorNode, offset: s.anchorOffset};
        var nf = f || {node: s.focusNode, offset: s.focusOffset};
        var oldOrder = positionCmp(s.anchorNode, s.anchorOffset, s.focusNode, s.focusOffset);
        var newOrder = positionCmp(na.node, na.offset, nf.node, nf.offset);
        // Never collapse or reverse the user's selection.
        if (!oldOrder || !newOrder || (oldOrder < 0) !== (newOrder < 0)) return;
        try { s.setBaseAndExtent(na.node, na.offset, nf.node, nf.offset); } catch (_) { }
    }
    window.__stNativeHandleActive = function (active) {
        nativeHandleActive = !!active;
        if (!nativeHandleActive) {
            setTimeout(fixFieldBoundaries, 90);
            setTimeout(fixFieldBoundaries, 260);
        }
    };

    // The DOM endpoint stays valid even when its native handle is far outside
    // the clipped #chat viewport. Chromium re-hit-tests both viewport handle
    // coordinates on each new drag, which can dislodge this fixed endpoint.
    // Capture before first MOVE; restore only if that endpoint changes.
    window.__stSelectionAnchorLock = (function () {
        var lockedNode = null, lockedOffset = 0, role = null;
        var lastPointX = NaN, lastPointY = NaN;
        var repairs = 0, lastRepair = -Infinity, repairing = false;

        function emptyRect(r) {
            return !r || (!r.top && !r.bottom && !r.left && !r.right);
        }
        // #chat: the original measurement, unchanged (its repair depends on
        // it). Settings panels: where the handle for this DOM end is drawn.
        // Beside a field or block Chromium reports an empty rect for the
        // collapsed range, so use the neighbouring line (or field) instead.
        function endpointRect(node, offset, forChat) {
            try {
                var r = document.createRange();
                r.setStart(node, offset);
                r.collapse(true);
                var rect = r.getBoundingClientRect();
                if (forChat || !emptyRect(rect) || node.nodeType !== 1) return rect;
                var after = node.childNodes[offset], before = node.childNodes[offset - 1];
                var near = after || before;
                if (near) {
                    var lines = document.createRange();
                    lines.selectNodeContents(near);
                    var rects = lines.getClientRects();
                    if (rects.length) {
                        var line = after ? rects[0] : rects[rects.length - 1];
                        if (!emptyRect(line)) return line;
                    }
                    var nr = document.createRange();
                    nr.selectNode(near);
                    var nearRect = nr.getBoundingClientRect();
                    if (!emptyRect(nearRect)) return nearRect;
                }
                return node.getBoundingClientRect();
            } catch (_) { return null; }
        }
        function same(node, offset) {
            return node === lockedNode && offset === lockedOffset;
        }
        function stop() {
            flushChatDrive();
            dropdownDrag = null;
            pageDrivenDropdown = null;
            pageDrivenChat = null;
            longPressActive = false;
            activeRegion = null;
            activeIsField = false;
            lockedNode = null; lockedOffset = 0; role = null;
            repairing = false; repairs = 0;
            lastPointX = NaN; lastPointY = NaN;
        }
        function repairIfNeeded() {
            // #chat only. In settings panels the point under the handle is
            // often a slider, input or unselectable label, and "repairing"
            // from it threw the selection to the top of the panel, which
            // Chromium then scrolled to at full speed.
            if (activeRegion !== chat || activeIsField) return;
            if (!role || repairing || !lockedNode || !lockedNode.isConnected ||
                !inRegion(lockedNode)) return;
            var sel = window.getSelection();
            if (!sel || !sel.rangeCount) return;
            var range = sel.getRangeAt(0);
            var fixedNode = role === 'upper' ? range.endContainer : range.startContainer;
            var fixedOffset = role === 'upper' ? range.endOffset : range.startOffset;
            if (same(fixedNode, fixedOffset)) return; // No rewriting during normal dragging.
            // If Chromium swapped the other endpoint at re-grab, recover the
            // moving caret from the *clamped* in-chat point rather than its
            // possibly corrupted native selection coordinates.
            var movingNode = null, movingOffset = 0;
            if (Number.isFinite(lastPointX) && Number.isFinite(lastPointY)) {
                var rect = visibleRect(activeRegion);
                var x = Math.max(rect.left + 3, Math.min(rect.right - 3, lastPointX));
                var y = Math.max(rect.top + 3, Math.min(rect.bottom - 3, lastPointY));
                var caret = document.caretRangeFromPoint && document.caretRangeFromPoint(x, y);
                if (caret && inRegion(caret.startContainer)) {
                    movingNode = caret.startContainer;
                    movingOffset = caret.startOffset;
                }
            }
            if (!movingNode) {
                movingNode = role === 'upper' ? range.startContainer : range.endContainer;
                movingOffset = role === 'upper' ? range.startOffset : range.endOffset;
            }
            if (!inRegion(movingNode)) return;
            var order = positionCmp(movingNode, movingOffset, lockedNode, lockedOffset);
            if (order === null || (role === 'upper' && order >= 0) ||
                (role === 'lower' && order <= 0)) return;
            // Avoid an endless native/JS selection tug-of-war in an unsupported
            // Chromium version: apply at most 12 targeted repairs per drag.
            var now = performance.now();
            if (repairs >= 12 || now - lastRepair < 48) return;
            repairing = true;
            try {
                sel.setBaseAndExtent(lockedNode, lockedOffset, movingNode, movingOffset);
                repairs++;
                lastRepair = now;
            } catch (_) {
                // Give up on repairs for this drag, but keep the region:
                // edge scrolling must carry on.
                role = null; lockedNode = null;
            } finally {
                repairing = false;
            }
        }
        return {
            // Called by the native side when a handle is grabbed. Returns
            // 'upper'/'lower' for a selection in #chat, 'upper:panel'/
            // 'lower:panel' for one in a settings panel; any other answer
            // makes the native side leave the drag entirely to Chromium.
            begin: function (x, y) {
                stop();
                var sel = window.getSelection();
                var field = hasPageSelection(sel) ? null : activeFieldSelection();
                if (field) {
                    // Inside a text field Chromium keeps both ends in place;
                    // only the region is clamped and scrolled (no DOM repair).
                    var fieldBox = fieldRegion(field);
                    if (!fieldBox) return 'outside';
                    activeRegion = fieldBox;
                    activeIsField = true;
                    setHandleDragging(true);
                    return 'lower:field';
                }
                if (!hasPageSelection(sel)) {
                    // The marker tip sits just below the selected text.
                    var dropdown = dropdownAt(x, y, [3, 8, 14]);
                    if (!dropdown) return 'none';
                    var dropdownBox = fieldRegion(dropdown);
                    if (!dropdownBox) return 'outside';
                    activeRegion = dropdownBox;
                    activeIsField = true;
                    dropdownDrag = dropdown;
                    setHandleDragging(true);
                    return inPopup(dropdownBox) ? 'lower:popup' : 'lower:panel';
                }
                var r = sel.getRangeAt(0);
                var forChat = inChat(sel.anchorNode) && inChat(sel.focusNode);
                var a = endpointRect(r.startContainer, r.startOffset, forChat);
                var b = endpointRect(r.endContainer, r.endOffset, forChat);
                if (!a || !b || !Number.isFinite(y)) return 'no-rect';
                // Pick the DOM endpoint nearest the real popup handle tip; in a
                // settings panel a single line is decided horizontally.
                var upperDistance = Math.abs(a.bottom - y);
                var lowerDistance = Math.abs(b.bottom - y);
                if (!forChat && Math.abs(upperDistance - lowerDistance) < 6 &&
                    Number.isFinite(x)) {
                    upperDistance = Math.abs(a.left - x);
                    lowerDistance = Math.abs(b.right - x);
                } else if (!forChat && mirrors.length && Number.isFinite(x)) {
                    // With box copies about, ends can sit on different lines
                    // but close together: use the straight-line distance to
                    // each marker's tip (x as well as y).
                    upperDistance = Math.hypot(a.left - x, a.bottom - y);
                    lowerDistance = Math.hypot(b.right - x, b.bottom - y);
                }
                role = upperDistance <= lowerDistance ? 'upper' : 'lower';
                // A near-tie, with the marker grabbed over a box's copy that has
                // exactly one end in it: that end is the one being moved.
                var grabbedIn = Math.abs(upperDistance - lowerDistance) < 20 ? mirrorAtPoint(x, y) : null;
                if (grabbedIn) {
                    var startIn = endpointMirror(r.startContainer, r.startOffset) === grabbedIn;
                    var endIn = endpointMirror(r.endContainer, r.endOffset) === grabbedIn;
                    if (startIn !== endIn) role = startIn ? 'upper' : 'lower';
                }
                var movingNode = role === 'upper' ? r.startContainer : r.endContainer;
                var movingOffset = role === 'upper' ? r.startOffset : r.endOffset;
                var region = selectionRegion(sel, movingNode);
                if (!region) { role = null; return 'outside'; }
                // A marker picked up inside a text box's copy stays in the box:
                // the box scrolls at its edges (Chromium's speed, as in a real
                // box). With the other marker outside, it comes out only once
                // the box has scrolled to its start or end (see mirrorPoint);
                // with both inside it never does. A box whose text all fits
                // doesn't hold it at all, unless both markers are in it.
                var heldIn = endpointMirror(movingNode, movingOffset);
                var fixedIn = role === 'upper' ? endpointMirror(r.endContainer, r.endOffset)
                    : endpointMirror(r.startContainer, r.startOffset);
                var bothIn = !!heldIn && heldIn === fixedIn;
                if (heldIn && (bothIn || heldIn.scrollHeight > heldIn.clientHeight + 1)) {
                    lockedNode = role === 'upper' ? r.endContainer : r.startContainer;
                    lockedOffset = role === 'upper' ? r.endOffset : r.startOffset;
                    lastPointX = x; lastPointY = y - 12;
                    activeRegion = heldIn;
                    mirrorHold = {mirror: heldIn, panel: region, release: !bothIn,
                        lastY: NaN, upTravel: 0, downTravel: 0,
                        scrolledUp: false, scrolledDown: false};
                    setHandleDragging(true);
                    return role + ':field';
                }
                lockedNode = role === 'upper' ? r.endContainer : r.startContainer;
                lockedOffset = role === 'upper' ? r.endOffset : r.startOffset;
                lastPointX = x; lastPointY = y - 12; // Caret is above the handle tip.
                activeRegion = region;
                setHandleDragging(true);
                if (region === chat) return role;
                return role + (inPopup(region) ? ':popup' : ':panel');
            },
            point: function (x, y) {
                trackDropdownPoint(x, y);
                mirrorPoint(x, y);
                if (!role) return;
                if (Number.isFinite(x)) lastPointX = x;
                if (Number.isFinite(y)) lastPointY = y;
            },
            lastX: function () { return lastPointX; },
            // The fixed end and the last point of the drag, read as it ends.
            state: function () {
                return {node: lockedNode, offset: lockedOffset, x: lastPointX, y: lastPointY};
            },
            check: repairIfNeeded,
            end: stop
        };
    })();
    // ---- Partial selection into text boxes -------------------------------
    // Chromium never lets a selection that starts in page text end partway
    // through a text box (textarea/input): it snaps that end to the box's edge.
    // So when a selection starts in page text in a panel or popup, each text
    // box there with text gets a read-only stand-in: a copy of its text in a
    // div drawn exactly over it (same font, size, line breaks and scroll). The
    // real box stays in place, invisible, keeping its space, so nothing moves
    // and SillyTavern still has its box; the copy is never written back. A
    // selection can then end anywhere in the copy, in either direction, and
    // the markers, Copy and Share work as for any page text. The real boxes
    // return as soon as the selection ends; tapping a copy puts the cursor
    // there in the real box. Selections that start inside a box are untouched.
    // Set to false to switch all of this off (whole-box behaviour as before).
    var PARTIAL_FIELD_MIRRORS = true;
    var mirrors = [];          // {field, mirror, visibility, value}
    var mirrorRegion = null;
    var mirrorRestoreTimer = 0, mirrorCheckTimer = 0, mirrorFrame = 0;
    var MIRROR_STYLE_PROPS = ['fontFamily', 'fontSize', 'fontWeight', 'fontStyle',
        'fontVariant', 'fontStretch', 'fontFeatureSettings', 'fontKerning',
        'letterSpacing', 'wordSpacing', 'lineHeight', 'textAlign', 'textIndent',
        'textTransform', 'textRendering', 'color', 'webkitTextFillColor', 'direction',
        'tabSize', 'paddingTop', 'paddingRight', 'paddingBottom', 'paddingLeft',
        'borderTopWidth', 'borderRightWidth', 'borderBottomWidth', 'borderLeftWidth',
        'borderTopStyle', 'borderRightStyle', 'borderBottomStyle', 'borderLeftStyle',
        'borderTopColor', 'borderRightColor', 'borderBottomColor', 'borderLeftColor',
        'borderTopLeftRadius', 'borderTopRightRadius', 'borderBottomRightRadius',
        'borderBottomLeftRadius', 'backgroundColor', 'backgroundImage',
        'backdropFilter', 'webkitBackdropFilter', 'boxShadow', 'wordBreak',
        'overflowWrap', 'hyphens', 'opacity'];
    function mirrored(field) {
        for (var i = 0; i < mirrors.length; i++) if (mirrors[i].field === field) return true;
        return false;
    }
    // The grey hint text of an empty box, drawn in its copy without being
    // text: it can't be selected or copied.
    function ensureMirrorStyle() {
        if (document.getElementById('__ktFieldMirrorStyle')) return;
        var style = document.createElement('style');
        style.id = '__ktFieldMirrorStyle';
        style.textContent = '.__ktFieldMirror[data-kt-hint]:empty::before{' +
            'content:attr(data-kt-hint);color:var(--kt-hint-colour,rgba(128,128,128,.7));' +
            '-webkit-text-fill-color:var(--kt-hint-colour,rgba(128,128,128,.7));' +
            'pointer-events:none;-webkit-user-select:none;user-select:none}';
        (document.head || document.documentElement).appendChild(style);
    }
    function fadedColour(colour) {
        var m = /rgba?\(([^)]+)\)/.exec(colour || '');
        if (!m) return '';
        var parts = m[1].split(',').map(function (v) { return parseFloat(v); });
        var alpha = parts.length > 3 && Number.isFinite(parts[3]) ? parts[3] : 1;
        return 'rgba(' + parts[0] + ',' + parts[1] + ',' + parts[2] + ',' + (alpha * 0.5) + ')';
    }
    function mirrorable(field, region) {
        // Number boxes (e.g. the slider value boxes) are copied too; password
        // boxes never are.
        if (!isTextField(field) || /^password$/i.test(field.type || '')) return false;
        if (field.id === 'send_textarea' || field === document.activeElement) return false;
        // Empty boxes are copied too (showing their grey hint text, which can't
        // be selected): letting go in one then just ends the selection there,
        // with nothing for the app to adjust.
        if (!field.parentNode || !inNode(region, field)) return false;
        if (field.closest('#chat')) return false;
        var r = field.getBoundingClientRect();
        return r.width > 0 && r.height > 0 && getComputedStyle(field).visibility !== 'hidden';
    }
    function makeMirror(field) {
        var cs = getComputedStyle(field);
        var div = document.createElement('div');
        div.className = '__ktFieldMirror';
        var st = div.style;
        for (var i = 0; i < MIRROR_STYLE_PROPS.length; i++) {
            var prop = MIRROR_STYLE_PROPS[i];
            if (cs[prop] !== undefined) st[prop] = cs[prop];
        }
        st.position = 'absolute';
        st.left = '0px';
        st.top = '0px';
        st.margin = '0';
        st.boxSizing = 'border-box';
        st.width = field.offsetWidth + 'px';
        st.height = field.offsetHeight + 'px';
        // A box with more text than fits: the copy scrolls too, with the same
        // scroll bar, by finger or by dragging the selection to its edge.
        var scrolls = field.tagName === 'TEXTAREA' && field.scrollHeight > field.clientHeight + 1;
        st.overflowX = 'hidden';
        st.overflowY = scrolls ? 'auto' : 'hidden';
        st.cursor = 'text';
        if (cs.zIndex !== 'auto') st.zIndex = cs.zIndex;
        st.setProperty('-webkit-user-select', 'text', 'important');
        st.setProperty('user-select', 'text', 'important');
        if (field.tagName === 'TEXTAREA') {
            st.whiteSpace = 'pre-wrap';
        } else {
            // One line, vertically centred as in a text input.
            st.whiteSpace = 'pre';
            var inner = field.offsetHeight -
                (parseFloat(cs.borderTopWidth) || 0) - (parseFloat(cs.borderBottomWidth) || 0) -
                (parseFloat(cs.paddingTop) || 0) - (parseFloat(cs.paddingBottom) || 0);
            if (inner > 0) st.lineHeight = inner + 'px';
        }
        // One text node: an offset in it is the same index in the box's value.
        div.textContent = field.value;
        if (!field.value) {
            ensureMirrorStyle();
            div.setAttribute('data-kt-hint', field.placeholder || '');
            var hint = '';
            try { hint = getComputedStyle(field, '::placeholder').color; } catch (_) { }
            // Some WebViews report the box's own text colour for its hint:
            // then draw the hint as a faded version of that colour instead.
            if (!hint || hint === cs.color) hint = fadedColour(cs.color);
            if (hint) st.setProperty('--kt-hint-colour', hint);
        }
        field.parentNode.insertBefore(div, field.nextSibling);
        // Same text width as the box, whatever scroll bar either one has.
        var widthDiff = div.clientWidth - field.clientWidth;
        if (Math.abs(widthDiff) >= 0.5) {
            st.paddingRight = Math.max(0, (parseFloat(cs.paddingRight) || 0) + widthDiff) + 'px';
        }
        div.scrollTop = field.scrollTop;
        div.scrollLeft = field.scrollLeft;
        div.addEventListener('click', onMirrorTap);
        return div;
    }
    // Keep each copy exactly over its box, whatever its positioned ancestor.
    function placeMirrors() {
        mirrorFrame = 0;
        var moves = [];
        for (var i = 0; i < mirrors.length; i++) {
            var f = mirrors[i].field.getBoundingClientRect();
            var r = mirrors[i].mirror.getBoundingClientRect();
            moves.push([f.left - r.left, f.top - r.top]);
        }
        for (var j = 0; j < mirrors.length; j++) {
            var st = mirrors[j].mirror.style;
            if (Math.abs(moves[j][0]) > 0.1) st.left = ((parseFloat(st.left) || 0) + moves[j][0]) + 'px';
            if (Math.abs(moves[j][1]) > 0.1) st.top = ((parseFloat(st.top) || 0) + moves[j][1]) + 'px';
        }
    }
    function scheduleMirrorPlacement() {
        if (mirrors.length && !mirrorFrame) mirrorFrame = requestAnimationFrame(placeMirrors);
    }
    function mirrorFieldsIn(region) {
        if (!PARTIAL_FIELD_MIRRORS || !region || region === chat || mirrorRegion === region) return;
        if (mirrors.length) restoreMirrors('new panel');
        var fields = region.querySelectorAll('textarea, input');
        var picked = [];
        for (var i = 0; i < fields.length && picked.length < 80; i++) {
            if (mirrorable(fields[i], region)) picked.push(fields[i]);
        }
        if (!picked.length) return;
        mirrorRegion = region;
        for (var j = 0; j < picked.length; j++) {
            try {
                mirrors.push({field: picked[j], mirror: makeMirror(picked[j]),
                    visibility: picked[j].style.visibility, value: picked[j].value});
            } catch (_) { }
        }
        placeMirrors();
        for (var k = 0; k < mirrors.length; k++) mirrors[k].field.style.visibility = 'hidden';
        mirrorCheckTimer = setInterval(checkMirrors, 400);
    }
    // reason: why the copies are going (only to make the calls readable).
    function restoreMirrors(reason) {
        clearTimeout(mirrorRestoreTimer);
        mirrorRestoreTimer = 0;
        clearInterval(mirrorCheckTimer);
        mirrorCheckTimer = 0;
        stopMirrorEdgeScroll();
        if (mirrorFrame) cancelAnimationFrame(mirrorFrame);
        mirrorFrame = 0;
        var list = mirrors;
        mirrors = [];
        mirrorRegion = null;
        for (var i = 0; i < list.length; i++) {
            list[i].mirror.removeEventListener('click', onMirrorTap);
            list[i].field.style.visibility = list[i].visibility;
            // The real box comes back scrolled to where the copy was left.
            if (list[i].field.value === list[i].value) {
                list[i].field.scrollTop = list[i].mirror.scrollTop;
                list[i].field.scrollLeft = list[i].mirror.scrollLeft;
            }
            if (list[i].mirror.parentNode) list[i].mirror.parentNode.removeChild(list[i].mirror);
        }
    }
    // The box changed, left the page or was focused by SillyTavern meanwhile:
    // put the real boxes back straight away.
    function checkMirrors() {
        if (!mirrors.length || !mirrorRegion || !mirrorRegion.isConnected) return restoreMirrors('panel gone');
        for (var i = 0; i < mirrors.length; i++) {
            var m = mirrors[i];
            if (!m.field.isConnected || !m.mirror.isConnected || m.field.value !== m.value ||
                m.field === document.activeElement) {
                return restoreMirrors(!m.field.isConnected ? 'box gone' : m.field.value !== m.value ?
                    'box text changed' : m.field === document.activeElement ? 'box focused' : 'copy gone');
            }
        }
    }
    // Tapping a copy: the real box, with the cursor where it was tapped.
    function onMirrorTap(e) {
        var m = null;
        for (var i = 0; i < mirrors.length; i++) {
            if (mirrors[i].mirror === e.currentTarget) m = mirrors[i];
        }
        if (!m || hasPageSelection(window.getSelection())) return;
        var offset = m.field.value.length;
        if (!m.field.value) offset = 0;
        var caret = document.caretRangeFromPoint && document.caretRangeFromPoint(e.clientX, e.clientY);
        if (caret && m.mirror.contains(caret.startContainer)) offset = caret.startOffset;
        var field = m.field;
        restoreMirrors('tap on copy');
        try {
            field.focus();
            if (supportsSelectionRange(field)) field.setSelectionRange(offset, offset);
        } catch (_) { }
    }
    // A marker picked up inside a copy is held there (begin() makes the copy
    // the drag's region, so the native side clamps to it and scrolls it).
    // With the other marker outside the box, it is let out once the box has
    // scrolled all the way in the direction it's being dragged: the drag's
    // region becomes the panel again and the marker carries on into the page.
    var mirrorHold = null;     // {mirror, panel, release}
    var MIRROR_RELEASE_ZONE = 24;
    function mirrorOfNode(node) {
        var el = node && (node.nodeType === 1 ? node : node.parentElement);
        var m = el && el.closest ? el.closest('.__ktFieldMirror') : null;
        return m && mirrors.some(function (x) { return x.mirror === m; }) ? m : null;
    }
    // The copy a selection end is in: inside its text, or parked right
    // against it (Chromium sometimes puts an end just after the copy element
    // when it was let go at the very end of the box's text).
    function endpointMirror(node, offset) {
        var m = mirrorOfNode(node);
        if (m || !node || node.nodeType !== 1) return m;
        var before = offset > 0 ? node.childNodes[offset - 1] : null;
        if (before && before.nodeType === 1 && before.classList &&
            before.classList.contains('__ktFieldMirror')) return mirrorOfNode(before);
        return null;
    }
    // The copy under a grabbed marker. The marker hangs below the text line
    // it belongs to, so allow some room below (and a little round) the copy.
    function mirrorAtPoint(x, y) {
        if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
        for (var i = 0; i < mirrors.length; i++) {
            var r = visibleRect(mirrors[i].mirror);
            if (r.bottom <= r.top) continue;
            if (x >= r.left - 16 && x <= r.right + 16 && y >= r.top - 4 && y <= r.bottom + 28) {
                return mirrors[i].mirror;
            }
        }
        return null;
    }
    // At the bottom of its text. On many phones scroll positions are
    // fractional, so the very end can sit up to a pixel short of the sums.
    function mirrorAtBottom(hold) {
        var m = hold.mirror;
        return !!hold.endDown || m.scrollTop + m.clientHeight >= m.scrollHeight - 1.5;
    }
    function mirrorPoint(x, y, afterScroll) {
        var hold = mirrorHold;
        if (!hold || !hold.release || activeRegion !== hold.mirror || !Number.isFinite(y)) return;
        var m = hold.mirror;
        // The part of the box actually on screen: that's what the native side
        // keeps the marker inside. A box partly hidden below (or above) the
        // panel's visible area could otherwise never reach its edge zone.
        var r = visibleRect(m);
        // How far the drag has recently gone up or down: a turn the other way
        // (more than finger wobble) starts the count again.
        // The first point after grabbing only sets where it started: the
        // native side may have pulled the marker's tip into the box.
        var dy = afterScroll || !Number.isFinite(hold.lastY) ? 0 : y - hold.lastY;
        if (!afterScroll) hold.lastY = y;
        if (dy > 0) {
            hold.downTravel += dy;
            if (dy > 2) { hold.upTravel = 0; hold.scrolledUp = false; }
        } else if (dy < 0) {
            hold.upTravel -= dy;
            if (dy < -2) { hold.downTravel = 0; hold.scrolledDown = false; hold.endDown = false; }
        }
        var atTop = m.scrollTop <= 0.5;
        var atBottom = mirrorAtBottom(hold);
        // Let it out only when the drag is heading toward that edge (not just
        // because it began on the first or last visible line), the box has
        // nothing left to scroll that way, and the point has reached the edge.
        // Picked up right at the edge it only needs a few px toward it: the
        // native side holds the point inside the box, so it can't go further.
        // The point is the caret, reported 12px above the marker's tip, and
        // the native side keeps the tip a few px inside the box: so at the
        // bottom edge it can never get closer than about 16px. Allow for that.
        var zone = Math.min(MIRROR_RELEASE_ZONE, (r.bottom - r.top) * 0.2);
        // Scrolled to the end by dragging that way: carry straight on out (the
        // finger is held at the edge, so further pushing can't be seen).
        if ((atTop && (hold.upTravel >= 4 || hold.scrolledUp) && y <= r.top + zone) ||
            (atBottom && (hold.downTravel >= 4 || hold.scrolledDown) &&
                y >= r.bottom - zone - 16)) {
            mirrorHold = null;
            activeRegion = hold.panel && hold.panel.isConnected ? hold.panel : mirrorRegion;
            report(true);
        }
    }
    // Kept for the restore/stop paths; the copies no longer scroll by
    // themselves while a marker passes through them.
    function stopMirrorEdgeScroll() { }
    // Both ends of the selection in the same copy, after a drag: move the
    // selection into the real box at the same spot (Cut and Paste then work,
    // and both markers stay in the box like any selection made inside it).
    var CONVERT_TO_REAL_BOX = true;
    function supportsSelectionRange(field) {
        return field.tagName === 'TEXTAREA' ||
            /^(text|search|url|tel|password)?$/i.test(field.type || '');
    }
    function selectionIntoRealBox() {
        if (!CONVERT_TO_REAL_BOX || activeRegion || nativeHandleActive) return;
        var s = window.getSelection();
        if (!hasPageSelection(s)) return;
        var m = mirrorOfNode(s.anchorNode);
        if (!m || mirrorOfNode(s.focusNode) !== m) return;
        var entry = null;
        for (var i = 0; i < mirrors.length; i++) if (mirrors[i].mirror === m) entry = mirrors[i];
        if (!entry || entry.field.value !== entry.value) return;
        // Number boxes can't have part of their text selected by code: keep
        // the selection in the copy (both markers stay in the box; Copy and
        // Share work, Cut and Paste don't).
        if (!supportsSelectionRange(entry.field)) return;
        var r = s.getRangeAt(0);
        var length = entry.field.value.length;
        function offsetOf(node, offset) {
            if (node.nodeType === 3) return Math.min(offset, length);
            return offset > 0 ? length : 0; // the copy element itself
        }
        var startOffset = offsetOf(r.startContainer, r.startOffset);
        var endOffset = offsetOf(r.endContainer, r.endOffset);
        var backward = positionCmp(s.focusNode, s.focusOffset, s.anchorNode, s.anchorOffset) < 0;
        var scrollTop = m.scrollTop, scrollLeft = m.scrollLeft;
        var field = entry.field;
        restoreMirrors('into real box');
        try {
            field.focus({preventScroll: true});
            field.setSelectionRange(startOffset, endOffset, backward ? 'backward' : 'forward');
            field.scrollTop = scrollTop;
            field.scrollLeft = scrollLeft;
        } catch (_) { }
    }

    // On each selection change: copies while a page selection lives in a
    // panel; real boxes back once it has ended (not during a drag).
    function updateMirrors() {
        if (!PARTIAL_FIELD_MIRRORS) return;
        var s = window.getSelection();
        if (hasPageSelection(s)) {
            clearTimeout(mirrorRestoreTimer);
            mirrorRestoreTimer = 0;
            // Still touching the panel that has the copies (an end left inside
            // a copy and moved around there, both ends moved into it, ...):
            // keep them. Rebuilding would delete the text the selection is in.
            // A box nested in its own scroll area would otherwise look like a
            // different region and do exactly that.
            if (mirrors.length && mirrorRegion &&
                (inNode(mirrorRegion, s.anchorNode) || inNode(mirrorRegion, s.focusNode))) return;
            var region = selectionRegion(s);
            if (region && region !== chat) mirrorFieldsIn(region);
            else if (region === chat && mirrors.length) restoreMirrors('moved to chat');
        } else if (mirrors.length && !mirrorRestoreTimer) {
            mirrorRestoreTimer = setTimeout(function () {
                mirrorRestoreTimer = 0;
                if (!hasPageSelection(window.getSelection()) && !nativeHandleActive &&
                    !activeRegion) restoreMirrors('selection cleared');
            }, 200);
        }
    }

    // ---- Long-press drag -------------------------------------------------
    // Called by the native side once a finger that long-pressed a word starts
    // dragging. Same regions and same scrolling as a handle drag; no DOM
    // endpoint repair (Chromium decides which end moves with the finger).
    // drive: true when the keyboard was up during this touch; a chat drag is
    // then driven by the page (answer 'chat:drive', see __stChatDriveBegin).
    window.__stLongPressDragBegin = function (drive) {
        var answer = longPressDragBegin();
        if (answer === 'chat' && drive && window.__stChatDriveBegin()) answer = 'chat:drive';
        return answer;
    };
    function longPressDragBegin() {
        var s = window.getSelection();
        var region = null, isField = false, longPressDropdown = null;
        longPressWord = null;
        if (lastSelectionChange > lastTouchStart && hasPageSelection(s)) {
            region = selectionRegion(s);
            var word = s.getRangeAt(0);
            longPressWord = {start: {node: word.startContainer, offset: word.startOffset},
                end: {node: word.endContainer, offset: word.endOffset}};
        } else if (!hasPageSelection(s) && !touchMovedEarly &&
                performance.now() - lastTouchStart >= 300) {
            // A genuine long press (no early movement) on a dropdown's text.
            var dropdown = dropdownAt(touchStartX, touchStartY, [0]);
            if (!dropdown) return 'none';
            region = fieldRegion(dropdown);
            isField = true;
            longPressDropdown = dropdown;
        } else {
            return 'stale';
        }
        if (!region) return 'outside';
        window.__stSelectionAnchorLock.end();
        activeRegion = region;
        activeIsField = isField;
        // Hold-and-drag: page-driven from the start (see __stDropdownDragTo).
        pageDrivenDropdown = longPressDropdown;
        longPressActive = true;
        setHandleDragging(true);
        if (longPressDropdown) return inPopup(region) ? 'dropdown:popup' : 'dropdown';
        if (region === chat && !isField) return 'chat';
        return inPopup(region) ? 'popup' : 'panel';
    }
    // A chat hold-and-drag begun while the keyboard was up. Chromium sets up
    // its own hold-drag at the long press, while the chat is still its
    // keyboard-up size; the keyboard then closes and the text moves under the
    // finger, and Chromium's drag goes wrong: it jumps to the top or bottom of
    // the chat, crawls, or stops. So for these the page moves the selection
    // itself, as for dropdowns: the long-pressed word stays selected and the
    // other end goes to the text under the (clamped) finger, on every move and
    // every edge-scroll step. Chromium only gets the end of the touch, and
    // then shows its markers on the selection as usual.
    window.__stChatDriveBegin = function () {
        if (!longPressActive || activeRegion !== chat || !longPressWord ||
            !longPressWord.start.node.isConnected || !longPressWord.end.node.isConnected) {
            return false;
        }
        pageDrivenChat = longPressWord;
        startCatchUp(longPressWord);
        return true;
    };
    // The text position under a point in the chat, or null. Only text counts:
    // over a gap, picture or button, caretRangeFromPoint can answer with the
    // chat's start or end, which is the very jump this avoids. Between lines,
    // paragraphs or messages the nearest text above or below is used, looked
    // for in small steps either way (on a tie, the way the finger is going),
    // so the end follows the finger line by line instead of stopping in a gap
    // and then skipping ahead once the finger reaches text again. Left of the
    // text (over an avatar, say) counts as the start of the line there.
    var DRIVE_REACH = 48, DRIVE_STEP = 3;
    function textCaret(x, y) {
        var caret = document.caretRangeFromPoint(x, y);
        return caret && caret.startContainer.nodeType === 3 && inChat(caret.startContainer)
            ? {node: caret.startContainer, offset: caret.startOffset} : null;
    }
    function textColumnX(x, y) {
        var el = document.elementFromPoint(x, y);
        var mes = el && el.closest ? el.closest('#chat .mes') : null;
        var text = mes && mes.querySelector('.mes_text');
        if (!text) return NaN;
        var r = text.getBoundingClientRect();
        if (r.width < 4) return NaN;
        return Math.max(r.left + 1, Math.min(r.right - 1, x));
    }
    function chatTextAt(x, y, direction) {
        if (!document.caretRangeFromPoint) return null;
        var box = visibleRect(chat);
        if (box.right - box.left < 10 || box.bottom - box.top < 10) return null;
        x = Math.max(box.left + 3, Math.min(box.right - 3, x));
        y = Math.max(box.top + 2, Math.min(box.bottom - 2, y));
        var hit = textCaret(x, y);
        if (hit) return hit;
        var columnX = textColumnX(x, y);
        if (Number.isFinite(columnX) && columnX !== x) {
            hit = textCaret(columnX, y);
            if (hit) return hit;
        }
        var first = direction < 0 ? -1 : 1;
        for (var d = DRIVE_STEP; d <= DRIVE_REACH; d += DRIVE_STEP) {
            for (var k = 0; k < 2; k++) {
                var py = y + (k === 0 ? first : -first) * d;
                if (py < box.top + 2 || py > box.bottom - 2) continue;
                hit = textCaret(x, py) ||
                    (Number.isFinite(columnX) && columnX !== x ? textCaret(columnX, py) : null);
                if (hit) return hit;
            }
        }
        return null;
    }
    // Moves arrive faster than the screen redraws (and each re-lays out the
    // page), so they're applied at most once per frame, always with the latest
    // point: the end moves every frame instead of catching up in jumps.
    //
    // At the start the finger has usually already moved on from the pressed
    // word (it kept moving while the keyboard closed). Rather than jumping
    // there in one go, the end sweeps from the word to the finger over a
    // fraction of a second, fast at first and slowing as it arrives; from then
    // on it follows the finger directly, with no lag.
    var DRIVE_EASE_MS = 9, DRIVE_CATCH_UP_MAX_MS = 75;
    var driveTarget = null, driveFrame = 0, driveLastY = NaN, driveDirection = 1;
    var driveShown = null, driveCatchUpStart = 0, driveLastTime = 0;
    function startCatchUp(word) {
        driveShown = null;
        try {
            var r = document.createRange();
            r.setStart(word.start.node, word.start.offset);
            r.setEnd(word.end.node, word.end.offset);
            var rect = r.getBoundingClientRect();
            if (rect && (rect.width || rect.height)) {
                driveShown = {x: (rect.left + rect.right) / 2, y: (rect.top + rect.bottom) / 2};
            }
        } catch (_) { }
        driveCatchUpStart = performance.now();
        driveLastTime = 0;
    }
    function chatDriveTo(x, y) {
        if (!pageDrivenChat || !Number.isFinite(x) || !Number.isFinite(y)) return;
        driveTarget = {x: x, y: y};
        if (!driveFrame) driveFrame = requestAnimationFrame(applyChatDrive);
    }
    // The finger lifted: the app calls this before ending Chromium's touch.
    window.__stChatDriveFlush = function () { flushChatDrive(); };
    // The drag is ending: go straight to the last point now, so it isn't lost.
    function flushChatDrive() {
        if (driveFrame) cancelAnimationFrame(driveFrame);
        driveFrame = 0;
        driveShown = null;
        if (driveTarget && pageDrivenChat) applyChatDrive();
        driveFrame = 0;
        driveTarget = null;
        driveLastY = NaN;
        driveDirection = 1;
    }
    function applyChatDrive() {
        driveFrame = 0;
        var target = driveTarget;
        var word = pageDrivenChat;
        if (!word || !target) return;
        if (!word.start.node.isConnected || !word.end.node.isConnected) return;
        var at = target;
        if (driveShown) {
            var now = performance.now();
            var dt = driveLastTime ? Math.min(50, now - driveLastTime) : 16;
            driveLastTime = now;
            var a = 1 - Math.exp(-dt / DRIVE_EASE_MS);
            driveShown.x += (target.x - driveShown.x) * a;
            driveShown.y += (target.y - driveShown.y) * a;
            if (Math.abs(target.y - driveShown.y) < 3 && Math.abs(target.x - driveShown.x) < 6 ||
                now - driveCatchUpStart > DRIVE_CATCH_UP_MAX_MS) {
                driveShown = null; // arrived: follow the finger directly from now on
            } else {
                at = {x: driveShown.x, y: driveShown.y};
                driveFrame = requestAnimationFrame(applyChatDrive);
            }
        }
        if (Number.isFinite(driveLastY) && Math.abs(at.y - driveLastY) > 0.5) {
            driveDirection = at.y > driveLastY ? 1 : -1;
        }
        driveLastY = at.y;
        var point = chatTextAt(at.x, at.y, driveDirection);
        if (!point) return; // nothing selectable near: keep the selection as it is
        var base, extent;
        if (positionCmp(point.node, point.offset, word.start.node, word.start.offset) < 0) {
            base = word.end; extent = point;           // dragged above the word
        } else if (positionCmp(point.node, point.offset, word.end.node, word.end.offset) > 0) {
            base = word.start; extent = point;         // dragged below the word
        } else {
            base = word.start; extent = word.end;      // still on the word
        }
        var s = window.getSelection();
        if (s.rangeCount === 1 && s.anchorNode === base.node && s.anchorOffset === base.offset &&
            s.focusNode === extent.node && s.focusOffset === extent.offset) return;
        try { s.setBaseAndExtent(base.node, base.offset, extent.node, extent.offset); } catch (_) { }
    }
    // After a page-driven chat drag Chromium doesn't show its markers: its
    // own drag never moved the selection, so as far as it knows there's
    // nothing to show them for. A tap on selected text shows them (and the
    // Copy menu) without changing the selection, so the app taps once. This
    // picks the spot: on selected text, near the end that was dragged, on
    // screen, and not on anything a tap would set off (link, button, image).
    var TAP_AVOID = 'a, button, img, video, audio, iframe, input, textarea, select, summary, ' +
        'label, [onclick], [role="button"], .mes_button, .mes_buttons, .extraMesButtons, ' +
        '.mes_edit_buttons, .swipe_left, .swipe_right, .avatar, .code-copy, .fa-solid, .fa-regular';
    window.__stChatTapPoint = function () {
        var s = window.getSelection();
        if (!hasPageSelection(s) || !inChat(s.anchorNode) || !inChat(s.focusNode) ||
            !document.caretRangeFromPoint) return '';
        var range = s.getRangeAt(0);
        var box = visibleRect(chat);
        var rects = Array.prototype.slice.call(range.getClientRects());
        var backward = positionCmp(s.focusNode, s.focusOffset, s.anchorNode, s.anchorOffset) < 0;
        if (!backward) rects.reverse(); // start looking at the dragged end
        for (var i = 0; i < rects.length && i < 60; i++) {
            var r = rects[i];
            if (r.width < 10 || r.height < 6) continue;
            var y = (r.top + r.bottom) / 2;
            if (y < box.top + 8 || y > box.bottom - 8) continue;
            var left = Math.max(r.left + 3, box.left + 8), right = Math.min(r.right - 3, box.right - 8);
            if (right - left < 4) continue;
            var xs = [(left + right) / 2, left + (right - left) * 0.25, left + (right - left) * 0.75];
            for (var j = 0; j < xs.length; j++) {
                var el = document.elementFromPoint(xs[j], y);
                if (!el || !inChat(el) || (el.closest && el.closest(TAP_AVOID))) continue;
                var caret = document.caretRangeFromPoint(xs[j], y);
                if (!caret || caret.startContainer.nodeType !== 3 ||
                    !range.isPointInRange(caret.startContainer, caret.startOffset) ||
                    positionCmp(caret.startContainer, caret.startOffset,
                        range.startContainer, range.startOffset) === 0 ||
                    positionCmp(caret.startContainer, caret.startOffset,
                        range.endContainer, range.endOffset) === 0) continue;
                return xs[j].toFixed(1) + ',' + y.toFixed(1);
            }
        }
        return '';
    };
    // Ends only a long-press drag, never a handle drag begun meanwhile.
    // x/y: where the finger was let go (CSS px), on a normal release.
    window.__stLongPressDragEnd = function (x, y) {
        if (longPressActive) setHandleDragging(false, x, y);
    };
    window.addEventListener('touchend', function () { stopMirrorEdgeScroll(); },
        {capture:true, passive:true});
    window.addEventListener('touchcancel', function () { stopMirrorEdgeScroll(); },
        {capture:true, passive:true});
    window.addEventListener('touchstart', function (e) {
        lastTouchStart = performance.now();
        var t = e.touches && e.touches[0];
        lastTouchY = t ? t.clientY : NaN;
        touchStartX = t ? t.clientX : NaN;
        touchStartY = t ? t.clientY : NaN;
        touchMovedEarly = !!(e.touches && e.touches.length > 1);
    }, {capture:true, passive:true});
    // Movement before the long-press time means a scroll, not a long press.
    window.addEventListener('touchmove', function (e) {
        if (e.touches && e.touches.length === 1) lastTouchY = e.touches[0].clientY;
        if (touchMovedEarly || performance.now() - lastTouchStart > 350) return;
        var t = e.touches && e.touches[0];
        if (!t || Math.abs(t.clientX - touchStartX) > 12 ||
            Math.abs(t.clientY - touchStartY) > 12) touchMovedEarly = true;
    }, {capture:true, passive:true});

    // Capture: text fields fire selectionchange/select at the field itself.
    // A selection made in the page while a text box (e.g. the chat box) still
    // has focus: take the focus off that box, as a browser does. Left
    // focused, Chromium keeps treating the selection as belonging to a box
    // being typed in, so its Copy/Paste menu keeps popping up and vanishing
    // during the drag and the marker's position gets confused.
    function releaseFieldFocus(s) {
        var el = document.activeElement;
        if (!isTextField(el) || !hasPageSelection(s)) return;
        if (inNode(el, s.anchorNode) || inNode(el, s.focusNode)) return;
        try { el.blur(); } catch (_) { }
    }
    document.addEventListener('selectionchange', function () {
        if (hasPageSelection(window.getSelection())) lastSelectionChange = performance.now();
        releaseFieldFocus(window.getSelection());
        noteChatFocus(window.getSelection());
        window.__stSelectionAnchorLock.check();
        scheduleConfine();
        updateMirrors();
        report(true);
    }, {capture:true, passive:true});
    document.addEventListener('select', function () { report(true); },
        {capture:true, passive:true});
    chat.addEventListener('scroll', function () { report(false); }, {passive:true});
    // Settings panels: report while the region of the selection scrolls.
    document.addEventListener('scroll', function (e) {
        scheduleMirrorPlacement();
        if (e.target !== chat && (e.target === activeRegion || e.target === reportRegion)) {
            report(false);
        }
    }, {capture:true, passive:true});
    window.addEventListener('resize', function () {
        scheduleMirrorPlacement();
        report(true);
    }, {passive:true});
    window.addEventListener('pageshow', function () { report(true); }, {passive:true});
    // The chat (or the panel being selected in) changing size during a
    // selection, e.g. while the keyboard slides away: re-measure, so the
    // markers are held to the area as it is now, not as it was.
    if (window.ResizeObserver) {
        var resizeQueued = false;
        var resizeWatcher = new ResizeObserver(function () {
            if (resizeQueued) return;
            resizeQueued = true;
            requestAnimationFrame(function () {
                resizeQueued = false;
                if (activeRegion || hasPageSelection(window.getSelection())) report(true);
            });
        });
        if (chat) resizeWatcher.observe(chat);
        var shellForResize = document.getElementById('sheld');
        if (shellForResize) resizeWatcher.observe(shellForResize);
    }
    report(true);
    return 'native-popup-handle-bridge-v29';
})();
