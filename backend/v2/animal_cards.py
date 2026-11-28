"""Closed voice-only catalogue. No child, history or model text is interpolated."""
import re
from typing import NamedTuple

from backend.v2.image_descriptions import catalogue_view


class Card(NamedTuple):
    answer: str
    clue: str
    correct: str
    another_clue: str


CARDS = (
    Card('兔子', '它有长长的耳朵，短短的尾巴，蹦蹦跳跳向前跑。你猜是谁？',
         '对啦！就是兔子。还想再猜一题吗？', '还没猜中。再想想，谁有两只长耳朵，还会蹦蹦跳跳？'),
    Card('大象', '它有长长的鼻子，大大的耳朵，还会用鼻子卷起青草。你猜是谁？',
         '对啦！就是大象。还想再猜一题吗？', '还没猜中。再想想，谁能用长鼻子卷起青草？'),
    Card('长颈鹿', '它的脖子很长，站着就能吃到高高树枝上的叶子。你猜是谁？',
         '猜对了，是长颈鹿！还要继续吗？', '还没猜中。它的脖子长，身上还有一块一块的斑纹。'),
    Card('斑马', '它看起来像马，身上却有黑白相间的条纹。你猜是谁？',
         '没错，是斑马！还想玩一题吗？', '还没猜中。它有马蹄，身上有黑白条纹。'),
)

OPEN = re.compile(r'(?:(?:我们|咱们)?(?:一起|来)?(?:玩)?猜动物(?:游戏)?(?:吧|好吗)?|玩个猜动物的游戏吧)')
NEXT = re.compile(r'(?:再给我出一个新的动物谜语|再来一题|换个动物|再出一道(?:题)?|再给我出一题)(?:吧)?')
NAMES = {'小兔子':'兔子', **{c.answer:c.answer for c in CARDS}}
GUESS = re.compile(r'(?:我猜是|我猜|是)?('+'|'.join(map(re.escape,NAMES))+')')


def complete_expected_answer(text, session, owner):
    """Reuse the owned card's normal verdict; admit one unambiguous utterance."""
    word=text.strip()
    if word.endswith(('。','！','!','.')):
        word=word[:-1]
    if not GUESS.fullmatch(word):
        return False
    card=propose(word,session,owner)
    return card is not None and card[1]['sentences']==[CARDS[card[0]].correct]


def complete_opening(text, session):
    """Only an explicit group invitation with a closing particle, in ordinary chat."""
    word=text.strip()
    if word and word[-1] in '。.!！?？':word=word[:-1]
    return (not session.private_mode and not session.management_paused and
            session.game.get('mode') in (None,'chat') and not session.secrets and
            word.startswith(('我们','咱们')) and word.endswith(('吧','好吗')) and
            OPEN.fullmatch(word) is not None)


def propose(text, session, owner, catalogue=(), *, visible_image=False):
    if not isinstance(text,str) or session.private_mode or session.management_paused:return None
    # Match the entire utterance. Question punctuation is accepted for game
    # invitations but a tentative answer is left to the semantic path.
    raw=text.strip();word=raw.rstrip('。.!！?？')
    tools=[]
    public=False
    mode=session.game.get('mode')
    if OPEN.fullmatch(word) and mode in (None,'chat') and not session.secrets:
        index=0;action='change';sentence=CARDS[index].clue
    else:
        if not owner or owner[:2]!=(session.session,session.topic):return None
        index=owner[2];card=CARDS[index]
        public=len(owner)==4 and owner[3]
        if (mode!='guess' or session.game.get('guess_role')!='setter' or
                session.secrets!=({} if public else {'answer':card.answer})):return None
        if NEXT.fullmatch(word) or OPEN.fullmatch(word):
            public=False;index=(index+1)%len(CARDS);action='change';sentence=CARDS[index].clue
        elif (guess:=GUESS.fullmatch(word)) and not raw.endswith(('？','?')):
            action='continue';sentence=card.correct if NAMES[guess[1]]==card.answer else card.another_clue
            public=public or sentence==card.correct
        elif (view:=catalogue_view(text,catalogue)) and view[1]:
            action='continue'
            sentence='我们猜完这题再看图吧。'
            if public:
                sentence='我们一起看看这张图吧。'
                tools=[dict(kind='show_image',asset_id=view[0])]
        elif catalogue and visible_image and word in {'收起来','把图片收起来','收起图片','把图收起来'}:
            action='continue';sentence='好的，把图收起来。'
            tools=[dict(kind='hide_image')]
        else:return None
    return index,dict(mode='guess',action=action,guess_role='setter',roles=['瓦力出题','孩子猜'],
                      rules='根据动物线索猜答案。',secrets={} if public else {'answer':CARDS[index].answer},
                      sentences=[sentence],anchors={},tools=tools)
