//! Strict selectors for mobile XML extensions. Upstream's XML helpers
//! are private. Keep absence distinct from ambiguity at trust boundaries.
use roxmltree::Node;

/// Some(None) means absent; duplicates and namespace collisions are invalid.
pub fn optional_child<'a, 'input>(
    parent: Node<'a, 'input>,
    name: &str,
) -> Option<Option<Node<'a, 'input>>> {
    let mut matches = parent
        .children()
        .filter(|n| n.is_element() && n.tag_name().name() == name);
    let first = matches.next();
    (matches.next().is_none() && first.is_none_or(|child| child.tag_name().namespace().is_none()))
        .then_some(first)
}

pub fn child<'a, 'input>(parent: Node<'a, 'input>, name: &str) -> Option<Node<'a, 'input>> {
    optional_child(parent, name)?
}

/// Combine direct text/CDATA without interpreting entities twice. Consumers
/// that require a single text node or forbid comments must check separately.
pub fn leaf(node: Node<'_, '_>) -> Option<String> {
    (!node.children().any(|n| n.is_element())).then(|| {
        node.children()
            .filter(|n| n.is_text())
            .filter_map(|n| n.text())
            .collect()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn xml_selectors_distinguish_missing_duplicate_nested_and_namespace_collisions() {
        let doc = roxmltree::Document::parse(
            r#"<m xmlns:p="urn:test">
            <a>1&amp;<![CDATA[<2>]]><!--ignored--></a><b>nested<t/></b>
            <c/><c/><p:d/><e/><p:e/><f/>
        </m>"#,
        )
        .unwrap();
        let root = doc.root_element();
        assert_eq!(optional_child(root, "absent"), Some(None));
        for name in ["c", "d", "e"] {
            assert!(optional_child(root, name).is_none());
        }
        assert_eq!(child(root, "a").and_then(leaf).as_deref(), Some("1&<2>"));
        assert_eq!(child(root, "f").and_then(leaf).as_deref(), Some(""));
        assert!(child(root, "b").and_then(leaf).is_none());
    }
}
