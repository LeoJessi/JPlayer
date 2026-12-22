/**
 * Class that represents the .ASS and .SSA subtitle file format
 *
 * <br><br>
 * Copyright (c) 2012 J. David Requejo <br>
 * j[dot]david[dot]requejo[at] Gmail
 * <br><br>
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software
 * and associated documentation files (the "Software"), to deal in the Software without restriction,
 * including without limitation the rights to use, copy, modify, merge, publish, distribute,
 * sublicense, and/or sell copies of the Software, and to permit persons to whom the Software
 * is furnished to do so, subject to the following conditions:
 * <br><br>
 * The above copyright notice and this permission notice shall be included in all copies
 * or substantial portions of the Software.
 * <br><br>
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED,
 * INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR
 * PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE
 * FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
 * OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
 * DEALINGS IN THE SOFTWARE.
 *
 * @author J. David REQUEJO
 *
 */

package top.jessi.videoplayer.extend.subtitle.format;


import top.jessi.videoplayer.extend.subtitle.model.Subtitle;
import top.jessi.videoplayer.extend.subtitle.model.Time;
import top.jessi.videoplayer.extend.subtitle.model.TimedTextObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;


public class FormatSRT implements TimedTextFileFormat {
    private static final java.util.regex.Pattern SRT_MARKUP = java.util.regex.Pattern.compile(
            "(?i)</?(?:b|i|u)>|</font>|<font\\s+color\\s*=\\s*['\"]?(?:#[0-9a-f]{6}|[a-z]+)['\"]?\\s*>"
                    + "|&(?:[a-z][a-z0-9]{0,31}|#[0-9]{1,7}|#x[0-9a-f]{1,6});");

    public TimedTextObject parseFile(String fileName, InputStream is) throws IOException {

        TimedTextObject tto = new TimedTextObject();
        tto.fileName = fileName;
        java.util.regex.Pattern timing = java.util.regex.Pattern.compile(
                "^(\\d{2}:\\d{2}:\\d{2}[,.]\\d{3})\\s*-->\\s*(\\d{2}:\\d{2}:\\d{2}[,.]\\d{3})(?:\\s+.*)?$");
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (line.matches("\\d+")) {
                    line = br.readLine();
                    if (line == null) break;
                    line = line.trim();
                }
                java.util.regex.Matcher match = timing.matcher(line);
                if (!match.matches()) {
                    if (tto.warnings.length() < 4096) tto.warnings += "Invalid SRT timing line.\n";
                    continue;
                }
                Subtitle caption = new Subtitle();
                caption.start = new Time("hh:mm:ss,ms", match.group(1).replace('.', ','));
                caption.end = new Time("hh:mm:ss,ms", match.group(2).replace('.', ','));
                StringBuilder text = new StringBuilder();
                while ((line = br.readLine()) != null && !line.trim().isEmpty()) {
                    if (text.length() > 0) text.append("<br />");
                    text.append(escapeSrtText(line));
                    if (text.length() > 65536) throw new IOException("Subtitle cue exceeds size limit");
                }
                if (caption.end.mseconds > caption.start.mseconds) {
                    caption.content = text.toString();
                    tto.addCaption(caption);
                }
            }
        }

        tto.built = true;
        return tto;
    }

    /** Keep common SRT formatting tags and HTML entities while escaping other text. */
    private static String escapeSrtText(String line) {
        java.util.regex.Matcher tags = SRT_MARKUP.matcher(line);
        StringBuilder result = new StringBuilder();
        int offset = 0;
        while (tags.find()) {
            result.append(android.text.TextUtils.htmlEncode(line.substring(offset, tags.start())));
            result.append(tags.group());
            offset = tags.end();
        }
        result.append(android.text.TextUtils.htmlEncode(line.substring(offset)));
        return result.toString();
    }

    public String[] toFile(TimedTextObject tto) {

        //first we check if the TimedTextObject had been built, otherwise...
        if (!tto.built)
            return null;

        //we will write the lines in an ArrayList,
        int index = 0;
        //the minimum size of the file is 4*number of captions, so we'll take some extra space.
        ArrayList<String> file = new ArrayList<String>(5 * tto.captions.size());
        //we iterate over our captions collection, they are ordered since they come from a TreeMap
        Collection<Subtitle> c = tto.captions.values();
        Iterator<Subtitle> itr = c.iterator();
        int captionNumber = 1;

        while (itr.hasNext()) {
            //new caption
            Subtitle current = itr.next();
            //number is written
            file.add(index++, "" + captionNumber++);
            //we check for offset value:
            if (tto.offset != 0) {
                current.start.mseconds += tto.offset;
                current.end.mseconds += tto.offset;
            }
            //time is written
            file.add(index++, current.start.getTime("hh:mm:ss,ms") + " --> " + current.end.getTime("hh:mm:ss,ms"));
            //offset is undone
            if (tto.offset != 0) {
                current.start.mseconds -= tto.offset;
                current.end.mseconds -= tto.offset;
            }
            //text is added
            String[] lines = cleanTextForSRT(current);
            int i = 0;
            while (i < lines.length)
                file.add(index++, "" + lines[i++]);
            //we add the next blank line
            file.add(index++, "");
        }

        String[] toReturn = new String[file.size()];
        for (int i = 0; i < toReturn.length; i++) {
            toReturn[i] = file.get(i);
        }
        return toReturn;
    }


    /* PRIVATE METHODS */

    /**
     * This method cleans caption.content of XML and parses line breaks.
     */
    private String[] cleanTextForSRT(Subtitle current) {
        String[] lines;
        String text = current.content;
        //add line breaks
        lines = text.split("<br />");
        //clean XML
        for (int i = 0; i < lines.length; i++) {
            //this will destroy all remaining XML tags
            if (!current.plainText) lines[i] = android.text.Html.fromHtml(lines[i]).toString();
        }
        return lines;
    }

}
