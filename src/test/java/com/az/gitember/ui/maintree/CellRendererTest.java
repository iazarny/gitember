package com.az.gitember.ui.maintree;

import com.az.gitember.data.ScmBranch;
import com.az.gitember.data.TreeNodeData;
import com.az.gitember.data.WorktreeInfo;
import com.az.gitember.ui.maintree.CellRenderer.NodeType;
import com.formdev.flatlaf.FlatLightLaf;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import javax.swing.tree.DefaultMutableTreeNode;
import java.awt.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The current worktree is highlighted in the main tree like the current local branch. */
class CellRendererTest {

    private JTree tree;
    private CellRenderer renderer;

    /**
     * The app always runs on FlatLaf. Under e.g. macOS Aqua the tree font is a UIResource font,
     * whose bold derivative DefaultTreeCellRenderer.setFont silently discards.
     */
    private static LookAndFeel previousLaf;

    @BeforeAll
    static void installFlatLaf() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            previousLaf = UIManager.getLookAndFeel();
            FlatLightLaf.setup();
        });
    }

    /** Surefire runs all unit test classes in one JVM: don't leak the L&F into them. */
    @org.junit.jupiter.api.AfterAll
    static void restoreLaf() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            try {
                if (previousLaf != null) {
                    UIManager.setLookAndFeel(previousLaf);
                }
            } catch (UnsupportedLookAndFeelException ignored) {
                // best effort
            }
        });
    }

    @org.junit.jupiter.api.BeforeEach
    void createTree() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            tree = new JTree();
            renderer = new CellRenderer();
        });
    }

    @Test
    void currentWorktree_isBoldWithCurrentBranchColor() throws Exception {
        for (NodeType type : new NodeType[]{NodeType.WORKTREE, NodeType.WORKTREE_MAIN}) {
            Component c = render(new TreeNodeData("feature (feature)", type, worktree(true)), false);
            assertTrue(c.getFont().isBold(), type + " should be bold");
            assertEquals(CellRenderer.currentBranchColor(), c.getForeground(), type + " color");
        }
    }

    @Test
    void otherWorktree_isPlain() throws Exception {
        Component c = render(new TreeNodeData("other (other)", NodeType.WORKTREE, worktree(false)), false);
        assertFalse(c.getFont().isBold());
        assertNotEquals(CellRenderer.currentBranchColor(), c.getForeground());
    }

    @Test
    void currentWorktree_usesHighlightSameAsCurrentBranch() throws Exception {
        ScmBranch head = new ScmBranch("master", "refs/heads/master", ScmBranch.BranchType.LOCAL, null);
        head.setHead(true);
        Component branch = render(new TreeNodeData("master", NodeType.BRANCH, head), false);
        Color branchColor = branch.getForeground();
        Font branchFont = branch.getFont();

        Component wt = render(new TreeNodeData("feature (feature)", NodeType.WORKTREE, worktree(true)), false);
        assertEquals(branchColor, wt.getForeground());
        assertEquals(branchFont, wt.getFont());
    }

    @Test
    void selectedCurrentWorktree_keepsSelectionColor() throws Exception {
        Component c = render(new TreeNodeData("feature (feature)", NodeType.WORKTREE, worktree(true)), true);
        assertTrue(c.getFont().isBold());
        assertNotEquals(CellRenderer.currentBranchColor(), c.getForeground());
    }

    private Component render(TreeNodeData data, boolean selected) throws Exception {
        Component[] out = new Component[1];
        SwingUtilities.invokeAndWait(() -> out[0] = renderer.getTreeCellRendererComponent(
                tree, new DefaultMutableTreeNode(data), selected, false, true, 0, false));
        return out[0];
    }

    private static WorktreeInfo worktree(boolean current) {
        return new WorktreeInfo("/tmp/feature", "0123456789abcdef", "refs/heads/feature",
                false, false, false, current);
    }
}
