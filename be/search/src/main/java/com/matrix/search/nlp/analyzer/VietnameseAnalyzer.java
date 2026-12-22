package com.matrix.search.nlp.analyzer;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.nlp.analyzer.VietnameseTokenFilter.Mode;
import com.matrix.search.nlp.service.VietnameseNlpServiceImpl;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.springframework.stereotype.Component;

/**
 * Shared Lucene {@link Analyzer} bean used consistently during indexing and searching.
 *
 * <p>Uses {@link Analyzer#PER_FIELD_REUSE_STRATEGY} so accented fields and folded
 * ({@code *_folded}) fields keep independent token pipelines without stopword removal:</p>
 * <ul>
 *     <li>Accented fields: {@link VietnameseTokenizer} -> {@link LowerCaseFilter}
 *         -> {@link VietnameseTokenFilter} ({@link Mode#ACCENTED})</li>
 *     <li>Folded fields: {@link VietnameseTokenizer} -> {@link LowerCaseFilter}
 *         -> {@link VietnameseTokenFilter} ({@link Mode#FOLDED})</li>
 * </ul>
 */
@Component
public class VietnameseAnalyzer extends Analyzer {

    private final VietnameseNlpServiceImpl nlpService;

    public VietnameseAnalyzer(VietnameseNlpServiceImpl nlpService) {
        super(PER_FIELD_REUSE_STRATEGY);
        this.nlpService = nlpService;
    }

    @Override
    protected TokenStreamComponents createComponents(String fieldName) {
        Tokenizer source = new VietnameseTokenizer(nlpService);
        TokenStream result = new LowerCaseFilter(source);
        Mode mode = LuceneFields.isFoldedField(fieldName) ? Mode.FOLDED : Mode.ACCENTED;
        result = new VietnameseTokenFilter(result, mode);
        return new TokenStreamComponents(source, result);
    }
}
