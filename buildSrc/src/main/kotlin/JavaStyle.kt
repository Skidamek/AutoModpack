// Java layout for Spotless's Eclipse step: tabs, 120 columns, one-line guards kept, and once a line wraps,
// parameters and chains go one per line. Keys are org.eclipse.jdt.core.formatter.* settings. Eclipse ignores an unknown key
// silently, so check a new key against DefaultCodeFormatterConstants before adding it.
val ECLIPSE_JAVA_STYLE: String =
	"""
	tabulation.char=tab
	tabulation.size=4
	indentation.size=4
	continuation_indentation=2
	continuation_indentation_for_array_initializer=2
	lineSplit=120
	comment.line_length=120
	join_wrapped_lines=true
	join_lines_in_comments=false
	comment.format_line_comments=false
	format_line_comment_starting_on_first_column=false
	comment.format_block_comments=false
	comment.format_javadoc_comments=false
	format_guardian_clause_on_one_line=false
	keep_then_statement_on_same_line=true
	keep_if_then_body_block_on_one_line=one_line_preserve
	keep_simple_for_body_on_same_line=true
	keep_simple_while_body_on_same_line=true
	keep_simple_do_while_body_on_same_line=true
	keep_else_statement_on_same_line=true
	compact_else_if=true
	keep_record_declaration_on_one_line=one_line_if_empty
	keep_type_declaration_on_one_line=one_line_if_empty
	keep_method_body_on_one_line=one_line_if_empty
	keep_lambda_body_block_on_one_line=one_line_if_single_item
	alignment_for_enum_constants=48
	alignment_for_parameters_in_method_declaration=48
	alignment_for_record_components=48
	alignment_for_superclass_in_type_declaration=16
	alignment_for_superinterfaces_in_type_declaration=16
	alignment_for_superinterfaces_in_record_declaration=16
	alignment_for_arguments_in_method_invocation=32
	alignment_for_arguments_in_allocation_expression=32
	alignment_for_selector_in_method_invocation=80
	alignment_for_conditional_expression=80
	alignment_for_conditional_expression_chain=48
	wrap_before_conditional_operator=true
	alignment_for_logical_operator=16
	wrap_before_logical_operator=true
	alignment_for_string_concatenation=16
	wrap_before_string_concatenation=true
	wrap_outer_expressions_when_nested=true
	insert_new_line_after_annotation_on_type=insert
	insert_new_line_after_annotation_on_method=insert
	insert_new_line_after_annotation_on_field=insert
	insert_new_line_after_annotation_on_local_variable=insert
	insert_new_line_after_annotation_on_parameter=do not insert
	number_of_empty_lines_to_preserve=1
	blank_lines_before_method=1
	blank_lines_before_field=0
	blank_lines_after_imports=1
	blank_lines_before_imports=1
	use_on_off_tags=false
	""".trimIndent()
		.lines()
		.filter { it.isNotBlank() }
		.joinToString("\n") { "org.eclipse.jdt.core.formatter.$it" }

// Checkstyle rules for what the formatter cannot enforce. Each rule caught real code before it landed here; add one only
// after a measured leak.
val CHECKSTYLE_RULES: String =
	"""
	<?xml version="1.0"?>
	<!DOCTYPE module PUBLIC "-//Checkstyle//DTD Checkstyle Configuration 1.3//EN" "https://checkstyle.org/dtds/configuration_1_3.dtd">
	<module name="Checker">
		<property name="charset" value="UTF-8"/>
		<module name="TreeWalker">
			<module name="AvoidStarImport">
				<property name="allowStaticMemberImports" value="true"/>
			</module>
			<!-- A body without braces must sit on the same line as its if, else, for, or while. -->
			<module name="NeedBraces">
				<property name="allowSingleLineStatement" value="true"/>
				<property name="tokens" value="LITERAL_IF,LITERAL_ELSE,LITERAL_FOR,LITERAL_WHILE,LITERAL_DO"/>
			</module>
			<!-- An empty catch needs a comment that says why swallowing is safe. -->
			<module name="EmptyCatchBlock"/>
			<module name="MatchXpath">
				<property name="query" value="//METHOD_CALL[./DOT/IDENT[@text='toLowerCase' or @text='toUpperCase']]/ELIST[count(./*) = 0]"/>
				<message key="matchxpath.match" value="toLowerCase and toUpperCase must name a locale: use Locale.ROOT"/>
			</module>
			<module name="MatchXpath">
				<property name="query" value="//QUESTION[.//QUESTION]"/>
				<message key="matchxpath.match" value="Nested ternary: use if/else, a switch, or a small helper"/>
			</module>
		</module>
	</module>
	""".trimIndent()
