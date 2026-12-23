import java.nio.file.Path;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.MultiTerms;
import org.apache.lucene.store.FSDirectory;

/** Read the last Lucene commit without opening an IndexWriter or starting Spring. */
class IndexStats {
    public static void main(String[] args) throws Exception {
        try (var directory = FSDirectory.open(Path.of(args[0]));
             var index = DirectoryReader.open(directory)) {
            var files = index.getIndexCommit().getFileNames();
            long bytes = 0;
            for (var file : files) bytes += directory.fileLength(file);
            System.out.printf("INDEX\t%d\t%d\t%d\t%d%n",
                    index.numDocs(), index.numDeletedDocs(), index.leaves().size(), bytes);
            for (String field : new String[]{"title", "description", "content",
                    "title_folded", "description_folded", "content_folded"}) {
                var terms = MultiTerms.getTerms(index, field);
                if (terms == null) continue;
                var iterator = terms.iterator();
                long vocabulary = 0;
                while (iterator.next() != null) vocabulary++;
                System.out.printf("FIELD\t%s\t%d\t%d\t%d\t%d%n", field, terms.getDocCount(),
                        vocabulary, terms.getSumTotalTermFreq(), terms.getSumDocFreq());
            }
        }
    }
}
